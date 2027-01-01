#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>

#include <algorithm>
#include <cctype>
#include <cstdint>
#include <mutex>
#include <string>
#include <sys/stat.h>
#include <thread>
#include <utility>
#include <vector>

namespace {

constexpr char kTag[] = "NexusJvmHost";
constexpr std::size_t kMaxPathLength = 4096;
constexpr std::size_t kMaxClasspathLength = 512 * 1024;
constexpr std::size_t kMaxArgumentLength = 32768;
constexpr jsize kMaxGameArguments = 16384;
constexpr jsize kMaxVmArguments = 64;

enum class State {
    kIdle,
    kStarting,
    kRunning,
    kFinished,
    kFailed
};

std::mutex gStateMutex;
State gState = State::kIdle;
std::string gMessage = "Guest JVM has not been started.";
bool gStartAttempted = false;
void* gJvmLibrary = nullptr;

void SetState(State state, std::string message) {
    std::lock_guard<std::mutex> lock(gStateMutex);
    gState = state;
    gMessage = std::move(message);
    __android_log_print(ANDROID_LOG_INFO, kTag, "%s", gMessage.c_str());
}

std::string JsonEscape(const std::string& value) {
    std::string output;
    output.reserve(value.size() + 16);
    for (char raw : value) {
        const auto ch = static_cast<unsigned char>(raw);
        switch (ch) {
            case '"': output += "\\\""; break;
            case '\\': output += "\\\\"; break;
            case '\b': output += "\\b"; break;
            case '\f': output += "\\f"; break;
            case '\n': output += "\\n"; break;
            case '\r': output += "\\r"; break;
            case '\t': output += "\\t"; break;
            default:
                if (ch < 0x20) {
                    constexpr char hex[] = "0123456789abcdef";
                    output += "\\u00";
                    output += hex[(ch >> 4) & 0x0f];
                    output += hex[ch & 0x0f];
                } else {
                    output += static_cast<char>(ch);
                }
        }
    }
    return output;
}

jstring ToJavaString(JNIEnv* env, const std::string& value) {
    return env->NewStringUTF(value.c_str());
}

bool ReadString(JNIEnv* env, jstring value, std::string* output, const char* label, std::size_t maximum) {
    if (value == nullptr || output == nullptr) {
        SetState(State::kFailed, std::string(label) + " is missing.");
        return false;
    }
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) {
        SetState(State::kFailed, std::string("Could not read ") + label + ".");
        return false;
    }
    output->assign(chars);
    env->ReleaseStringUTFChars(value, chars);
    if (output->empty() || output->size() > maximum) {
        SetState(State::kFailed, std::string(label) + " has an invalid length.");
        return false;
    }
    return true;
}

bool ReadArray(JNIEnv* env, jobjectArray array, std::vector<std::string>* output,
               jsize maximum, const char* label) {
    if (array == nullptr || output == nullptr) {
        SetState(State::kFailed, std::string(label) + " array is missing.");
        return false;
    }
    const jsize count = env->GetArrayLength(array);
    if (count < 0 || count > maximum) {
        SetState(State::kFailed, std::string(label) + " array exceeds its limit.");
        return false;
    }
    output->clear();
    output->reserve(static_cast<std::size_t>(count));
    for (jsize index = 0; index < count; ++index) {
        auto item = static_cast<jstring>(env->GetObjectArrayElement(array, index));
        if (item == nullptr) {
            SetState(State::kFailed, std::string(label) + " contains a null entry.");
            return false;
        }
        const char* chars = env->GetStringUTFChars(item, nullptr);
        if (chars == nullptr) {
            env->DeleteLocalRef(item);
            SetState(State::kFailed, std::string("Could not read an entry in ") + label + ".");
            return false;
        }
        std::string value(chars);
        env->ReleaseStringUTFChars(item, chars);
        env->DeleteLocalRef(item);
        if (value.empty() || value.size() > kMaxArgumentLength) {
            SetState(State::kFailed, std::string(label) + " contains an invalid entry.");
            return false;
        }
        output->push_back(std::move(value));
    }
    return true;
}

bool IsRegularFile(const std::string& path) {
    struct stat info {};
    return stat(path.c_str(), &info) == 0 && S_ISREG(info.st_mode);
}

bool IsDirectory(const std::string& path) {
    struct stat info {};
    return stat(path.c_str(), &info) == 0 && S_ISDIR(info.st_mode);
}

bool IsValidMainClass(const std::string& name) {
    if (name.empty() || name.size() > 512) return false;
    bool previousDot = true;
    for (char raw : name) {
        const auto ch = static_cast<unsigned char>(raw);
        if (ch == '.') {
            if (previousDot) return false;
            previousDot = true;
        } else if (std::isalnum(ch) != 0 || ch == '_' || ch == '$') {
            previousDot = false;
        } else {
            return false;
        }
    }
    return !previousDot;
}

bool IsSafeVmOption(const std::string& option) {
    if (option.empty() || option.size() > kMaxArgumentLength || option[0] != '-') return false;
    static const char* const reserved[] = {
        "-Djava.home=", "-Djava.class.path=", "-Djava.library.path=",
        "-Djava.io.tmpdir=", "-Duser.dir=", "-Duser.home=",
        "-Dorg.lwjgl.librarypath=", "-cp", "-classpath",
        "-agentlib:", "-agentpath:", "-javaagent:", "-Xrun"
    };
    for (const char* prefix : reserved) {
        const std::string value(prefix);
        if (option == value || option.rfind(value, 0) == 0) return false;
    }
    return option.find('\0') == std::string::npos;
}

void DescribeAndClearException(JNIEnv* env, const char* context) {
    if (env->ExceptionCheck()) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "Java exception while %s.", context);
        env->ExceptionDescribe();
        env->ExceptionClear();
    }
}

void RunGuestJvm(
        std::string javaHome,
        std::string jvmPath,
        std::string classpath,
        std::string nativePath,
        std::string gameDirectory,
        std::string temporaryDirectory,
        std::string mainClass,
        std::vector<std::string> gameArguments,
        std::vector<std::string> vmArguments) {
    void* library = dlopen(jvmPath.c_str(), RTLD_NOW | RTLD_GLOBAL);
    if (library == nullptr) {
        const char* detail = dlerror();
        SetState(State::kFailed, std::string("Could not load Android HotSpot libjvm.so: ")
                + (detail == nullptr ? "unknown dynamic-linker error" : detail));
        return;
    }

    using CreateJavaVm = jint (JNICALL *)(JavaVM**, void**, void*);
    auto createJavaVm = reinterpret_cast<CreateJavaVm>(dlsym(library, "JNI_CreateJavaVM"));
    if (createJavaVm == nullptr) {
        const char* detail = dlerror();
        SetState(State::kFailed, std::string("The runtime does not export JNI_CreateJavaVM: ")
                + (detail == nullptr ? "symbol not found" : detail));
        dlclose(library);
        return;
    }

    std::vector<std::string> optionStorage;
    optionStorage.reserve(vmArguments.size() + 9);
    optionStorage.push_back("-Djava.home=" + javaHome);
    optionStorage.push_back("-Djava.class.path=" + classpath);
    optionStorage.push_back("-Djava.library.path=" + nativePath);
    optionStorage.push_back("-Dorg.lwjgl.librarypath=" + nativePath);
    optionStorage.push_back("-Djava.io.tmpdir=" + temporaryDirectory);
    optionStorage.push_back("-Duser.home=" + gameDirectory);
    optionStorage.push_back("-Duser.dir=" + gameDirectory);
    optionStorage.push_back("-Dfile.encoding=UTF-8");
    optionStorage.push_back("-Djava.awt.headless=true");
    optionStorage.insert(optionStorage.end(), vmArguments.begin(), vmArguments.end());

    std::vector<JavaVMOption> options;
    options.reserve(optionStorage.size());
    for (std::string& value : optionStorage) {
        options.push_back(JavaVMOption{value.data(), nullptr});
    }

    JavaVMInitArgs initArgs {};
    initArgs.version = JNI_VERSION_1_6;
    initArgs.nOptions = static_cast<jint>(options.size());
    initArgs.options = options.data();
    initArgs.ignoreUnrecognized = JNI_FALSE;

    JavaVM* vm = nullptr;
    JNIEnv* env = nullptr;
    const jint createResult = createJavaVm(&vm, reinterpret_cast<void**>(&env), &initArgs);
    if (createResult != JNI_OK || vm == nullptr || env == nullptr) {
        SetState(State::kFailed, "JNI_CreateJavaVM failed with code "
                + std::to_string(createResult) + ".");
        return;
    }

    {
        std::lock_guard<std::mutex> lock(gStateMutex);
        gJvmLibrary = library; // Keep libjvm loaded for the entire guest VM lifetime.
        gState = State::kRunning;
        gMessage = "Guest JVM started. Loading Minecraft main class.";
    }
    __android_log_print(ANDROID_LOG_INFO, kTag, "%s", "Guest JVM started.");

    std::replace(mainClass.begin(), mainClass.end(), '.', '/');
    jclass mainType = env->FindClass(mainClass.c_str());
    if (mainType == nullptr || env->ExceptionCheck()) {
        DescribeAndClearException(env, "resolving the Minecraft main class");
        SetState(State::kFailed, "The Minecraft main class could not be loaded from the prepared classpath.");
    } else {
        jmethodID mainMethod = env->GetStaticMethodID(mainType, "main", "([Ljava/lang/String;)V");
        if (mainMethod == nullptr || env->ExceptionCheck()) {
            DescribeAndClearException(env, "resolving the Minecraft main method");
            SetState(State::kFailed, "The Minecraft main class has no supported public static main method.");
        } else {
            jclass stringType = env->FindClass("java/lang/String");
            jobjectArray arguments = stringType == nullptr ? nullptr
                    : env->NewObjectArray(static_cast<jsize>(gameArguments.size()), stringType, nullptr);
            if (arguments == nullptr || env->ExceptionCheck()) {
                DescribeAndClearException(env, "creating the Minecraft argument array");
                SetState(State::kFailed, "Could not allocate the Minecraft argument array.");
            } else {
                bool argumentsReady = true;
                for (std::size_t index = 0; index < gameArguments.size(); ++index) {
                    jstring value = env->NewStringUTF(gameArguments[index].c_str());
                    if (value == nullptr || env->ExceptionCheck()) {
                        argumentsReady = false;
                        DescribeAndClearException(env, "converting a Minecraft argument");
                        break;
                    }
                    env->SetObjectArrayElement(arguments, static_cast<jsize>(index), value);
                    env->DeleteLocalRef(value);
                    if (env->ExceptionCheck()) {
                        argumentsReady = false;
                        DescribeAndClearException(env, "setting a Minecraft argument");
                        break;
                    }
                }
                if (!argumentsReady) {
                    SetState(State::kFailed, "A Minecraft launch argument could not be prepared.");
                } else {
                    SetState(State::kRunning, "Minecraft main entry point is running inside the guest JVM.");
                    env->CallStaticVoidMethod(mainType, mainMethod, arguments);
                    if (env->ExceptionCheck()) {
                        DescribeAndClearException(env, "running Minecraft");
                        SetState(State::kFailed, "Minecraft exited with an uncaught Java exception. Check the Android log.");
                    } else {
                        SetState(State::kRunning, "Minecraft main returned; waiting for remaining guest JVM threads.");
                    }
                }
                env->DeleteLocalRef(arguments);
                env->DeleteLocalRef(stringType);
            }
        }
        env->DeleteLocalRef(mainType);
    }

    const jint destroyResult = vm->DestroyJavaVM();
    if (destroyResult == JNI_OK) {
        SetState(State::kFinished, "Guest JVM stopped.");
    } else {
        SetState(State::kFailed, "DestroyJavaVM returned code " + std::to_string(destroyResult) + ".");
    }
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_site_nexusclient_NexusJvmHost_nativeStart(
        JNIEnv* env,
        jclass,
        jstring javaHomeValue,
        jstring jvmPathValue,
        jstring classpathValue,
        jstring nativePathValue,
        jstring gameDirectoryValue,
        jstring temporaryDirectoryValue,
        jstring mainClassValue,
        jobjectArray gameArgumentsValue,
        jobjectArray vmArgumentsValue) {
    std::string javaHome;
    std::string jvmPath;
    std::string classpath;
    std::string nativePath;
    std::string gameDirectory;
    std::string temporaryDirectory;
    std::string mainClass;
    std::vector<std::string> gameArguments;
    std::vector<std::string> vmArguments;

    if (!ReadString(env, javaHomeValue, &javaHome, "Java home", kMaxPathLength)
            || !ReadString(env, jvmPathValue, &jvmPath, "JVM library path", kMaxPathLength)
            || !ReadString(env, classpathValue, &classpath, "Minecraft classpath", kMaxClasspathLength)
            || !ReadString(env, nativePathValue, &nativePath, "native library directory", kMaxPathLength)
            || !ReadString(env, gameDirectoryValue, &gameDirectory, "game directory", kMaxPathLength)
            || !ReadString(env, temporaryDirectoryValue, &temporaryDirectory, "temporary directory", kMaxPathLength)
            || !ReadString(env, mainClassValue, &mainClass, "Minecraft main class", 512)
            || !ReadArray(env, gameArgumentsValue, &gameArguments, kMaxGameArguments, "game arguments")
            || !ReadArray(env, vmArgumentsValue, &vmArguments, kMaxVmArguments, "JVM arguments")) {
        return ToJavaString(env, "{\"ok\":false,\"state\":\"failed\",\"message\":\"Invalid JVM launch input.\"}");
    }

    constexpr char kJvmSuffix[] = "/libjvm.so";
    const std::string jvmSuffix(kJvmSuffix);
    const bool hasJvmSuffix = jvmPath.size() >= jvmSuffix.size()
            && jvmPath.compare(jvmPath.size() - jvmSuffix.size(), jvmSuffix.size(), jvmSuffix) == 0;
    if (!hasJvmSuffix || !IsDirectory(javaHome) || !IsRegularFile(jvmPath)
            || !IsDirectory(nativePath) || !IsDirectory(gameDirectory)
            || !IsDirectory(temporaryDirectory) || !IsValidMainClass(mainClass)) {
        return ToJavaString(env, "{\"ok\":false,\"state\":\"failed\",\"message\":\"JVM paths or main class failed validation.\"}");
    }

    // JNI_CreateJavaVM does not parse the Java launcher -cp/-classpath
    // switches. The classpath is passed separately as java.class.path.
    std::vector<std::string> normalizedVmArguments;
    normalizedVmArguments.reserve(vmArguments.size());
    for (std::size_t index = 0; index < vmArguments.size(); ++index) {
        const std::string& option = vmArguments[index];
        if (option == "-cp" || option == "-classpath") {
            if (index + 1 >= vmArguments.size() || vmArguments[index + 1].empty()) {
                return ToJavaString(env, "{\"ok\":false,\"state\":\"failed\",\"message\":\"The launch specification contains an incomplete classpath option.\"}");
            }
            ++index;
            continue;
        }
        if (option.rfind("-Djava.class.path=", 0) == 0
                || option.rfind("-Djava.home=", 0) == 0
                || option.rfind("-Djava.library.path=", 0) == 0
                || option.rfind("-Djava.io.tmpdir=", 0) == 0
                || option.rfind("-Duser.dir=", 0) == 0
                || option.rfind("-Duser.home=", 0) == 0
                || option.rfind("-Dorg.lwjgl.librarypath=", 0) == 0) {
            continue;
        }
        if (!IsSafeVmOption(option)) {
            return ToJavaString(env, "{\"ok\":false,\"state\":\"failed\",\"message\":\"A JVM option is invalid or attempts to override a protected runtime setting.\"}");
        }
        normalizedVmArguments.push_back(option);
    }

    {
        std::lock_guard<std::mutex> lock(gStateMutex);
        if (gStartAttempted) {
            return ToJavaString(env, "{\"ok\":false,\"state\":\"rejected\",\"message\":\"A guest JVM has already been started in this app process. Restart Underskye Launcher before another session.\"}");
        }
        gStartAttempted = true;
        gState = State::kStarting;
        gMessage = "Starting the Android HotSpot runtime.";
    }

    try {
        std::thread worker(
                [javaHome = std::move(javaHome),
                 jvmPath = std::move(jvmPath),
                 classpath = std::move(classpath),
                 nativePath = std::move(nativePath),
                 gameDirectory = std::move(gameDirectory),
                 temporaryDirectory = std::move(temporaryDirectory),
                 mainClass = std::move(mainClass),
                 gameArguments = std::move(gameArguments),
                 vmArguments = std::move(normalizedVmArguments)]() mutable {
                    try {
                        RunGuestJvm(
                                std::move(javaHome), std::move(jvmPath),
                                std::move(classpath), std::move(nativePath),
                                std::move(gameDirectory), std::move(temporaryDirectory),
                                std::move(mainClass), std::move(gameArguments),
                                std::move(vmArguments));
                    } catch (const std::exception& error) {
                        SetState(State::kFailed,
                                std::string("Unhandled guest JVM startup error: ") + error.what());
                    } catch (...) {
                        SetState(State::kFailed, "Unknown unhandled guest JVM startup error.");
                    }
                });
        worker.detach();
    } catch (const std::exception& error) {
        SetState(State::kFailed, std::string("Could not create the JVM worker thread: ") + error.what());
        return ToJavaString(env, "{\"ok\":false,\"state\":\"failed\",\"message\":\"Could not create the JVM worker thread.\"}");
    }
    return ToJavaString(env, "{\"ok\":true,\"state\":\"starting\",\"message\":\"Guest JVM startup requested.\"}");
}

extern "C" JNIEXPORT jstring JNICALL
Java_site_nexusclient_NexusJvmHost_nativeStatus(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lock(gStateMutex);
    const char* state = "idle";
    switch (gState) {
        case State::kIdle: state = "idle"; break;
        case State::kStarting: state = "starting"; break;
        case State::kRunning: state = "running"; break;
        case State::kFinished: state = "finished"; break;
        case State::kFailed: state = "failed"; break;
    }
    const std::string result = std::string("{\"state\":\"") + state
            + "\",\"message\":\"" + JsonEscape(gMessage) + "\"}";
    return ToJavaString(env, result);
}
