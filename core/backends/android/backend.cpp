#include <backend.h>
#include "android_backend.h"
#include <core.h>
#include <gui/menus/display.h>
#include <gui/widgets/waterfall.h>
#include <gui/gui.h>
#include <gui/brown/tx_hotkey.h>
#include <signal_path/signal_path.h>
#include "imgui.h"
#include "imgui_impl_android.h"
#include "imgui_impl_opengl3.h"
#include <android/log.h>
#include <android_native_app_glue.h>
#include <android/asset_manager.h>
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <stdint.h>
#include <gui/icons.h>
#include <gui/style.h>
#include <gui/menus/theme.h>
#include <filesystem>
#include <implot/implot.h>
#include <gui/menus/display.h>
#include <utils/usleep.h>
#include <chrono>
#include <thread>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>
#include <poll.h>
#include <unistd.h>
#include <fcntl.h>
#include <cerrno>

// Credit to the ImGui android OpenGL3 example for a lot of this code!

namespace backend {
    SDRPP_EXPORT struct android_app* app = NULL;
    EGLDisplay _EglDisplay = EGL_NO_DISPLAY;
    EGLSurface _EglSurface = EGL_NO_SURFACE;
    EGLContext _EglContext = EGL_NO_CONTEXT;
    bool _Initialized = false;
    char _LogTag[] = "SDR++";
    bool initialized = false;
    bool pauseRendering = false;
    bool exited = false;

    // Forward declaration
    int ShowSoftKeyboardInput();
    int PollUnicodeChars();

    void doPartialInit() {
        std::string root = std::string(core::getRoot());
        backend::init();
        style::loadFonts(root + "/res"); // TODO: Don't hardcode, use config
        icons::load(root + "/res");
        thememenu::applyTheme();
        ImGui::GetStyle().ScaleAllSizes(style::uiScale);
        gui::mainWindow.setFirstMenuRender();
    }

    std::string httpGet(const std::string& url) {
        JNIEnv* java_env;
        JavaVM* java_vm = backend::app->activity->vm;
        jint jni_return = java_vm->AttachCurrentThread(&java_env, NULL);
        if (jni_return != JNI_OK)
            return "#ERROR:JNI:Could not attach to thread";

        // Find class
        jclass mainActivityClass = java_env->GetObjectClass(app->activity->clazz);
        if (!mainActivityClass)
            return "#ERROR:JNI:MainActivity class not found";

        // Find method
        jmethodID httpGetMethodId = java_env->GetMethodID(mainActivityClass, "httpGet", "(Ljava/lang/String;)Ljava/lang/String;");
        if (!httpGetMethodId)
            return "#ERROR:JNI:MainActivity.httpGet method not found";

        // Convert std::string to jstring
        jstring url_jstring = java_env->NewStringUTF(url.c_str());

        // Call method
        jobject result_jstring = java_env->CallObjectMethod(app->activity->clazz, httpGetMethodId, url_jstring);

        // Convert jstring to std::string
        const char *result_cstr = java_env->GetStringUTFChars((jstring) result_jstring, NULL);
        std::string result(result_cstr);
        java_env->ReleaseStringUTFChars((jstring) result_jstring, result_cstr);

        return result;
    }


    void androidHapticFeedback() {
        JavaVM* java_vm = app->activity->vm;
        JNIEnv* java_env = NULL;
        jint jni_return = java_vm->GetEnv((void**)&java_env, JNI_VERSION_1_6);
        if (jni_return == JNI_ERR)
            return;

        jni_return = java_vm->AttachCurrentThread(&java_env, NULL);
        if (jni_return != JNI_OK)
            return;

        jclass native_activity_clazz = java_env->GetObjectClass(app->activity->clazz);

        jmethodID methodId = java_env->GetMethodID(native_activity_clazz, "performHapticFeedback", "()V");
        if (methodId == nullptr) {
            return;
        }

        java_env->CallVoidMethod(app->activity->clazz, methodId);

        java_vm->DetachCurrentThread();

    }

    void doPermissionsDialogs() {
        JavaVM* java_vm = app->activity->vm;
        JNIEnv* java_env = NULL;
        jint jni_return = java_vm->GetEnv((void**)&java_env, JNI_VERSION_1_6);
        if (jni_return == JNI_ERR)
            return;

        jni_return = java_vm->AttachCurrentThread(&java_env, NULL);
        if (jni_return != JNI_OK)
            return;

        jclass native_activity_clazz = java_env->GetObjectClass(app->activity->clazz);

        jmethodID methodId = java_env->GetMethodID(native_activity_clazz, "doPermissionsDialogs", "()V");
        if (methodId == nullptr) {
            return;
        }

        java_env->CallVoidMethod(app->activity->clazz, methodId);

        java_vm->DetachCurrentThread();

    }


    void handleAppCmd(struct android_app* app, int32_t appCmd) {
        switch (appCmd) {
        case APP_CMD_SAVE_STATE:
            flog::warn("APP_CMD_SAVE_STATE");
            break;
        case APP_CMD_INIT_WINDOW:
            flog::warn("APP_CMD_INIT_WINDOW");
            if (pauseRendering && !exited) {
                doPartialInit();
                pauseRendering = false;
            }
            exited = false;
            break;
        case APP_CMD_TERM_WINDOW:
            flog::warn("APP_CMD_TERM_WINDOW");
            pauseRendering = true;
            backend::end();
            break;
        case APP_CMD_GAINED_FOCUS:
            flog::warn("APP_CMD_GAINED_FOCUS");
            gui::waterfall.updateWaterfallFb("onfocus");// recover textures
            break;
        case APP_CMD_LOST_FOCUS:
            flog::warn("APP_CMD_LOST_FOCUS");
            break;
        }
    }

    int32_t handleInputEvent(struct android_app* app, AInputEvent* inputEvent) {
        bool qsoPanelShown = gui::mainWindow.qsoMode == MobileMainWindow::VIEW_QSO ||
            (gui::mainWindow.qsoMode == MobileMainWindow::VIEW_CONFIG && gui::mainWindow.prevMode == MobileMainWindow::VIEW_QSO);
        ImGui_ImplAndroid_SetCaptureVolumeKeys(gui::volumeKeyActsAsPtt(
            sigpath::transmitter != nullptr,
            displaymenu::transcieverLayout != displaymenu::TRAL_NONE,
            qsoPanelShown));
        return ImGui_ImplAndroid_HandleInputEvent(inputEvent);
    }

    int aquireWindow() {
        while (!app->window) {
            flog::warn("Waiting on the shitty window thing"); std::this_thread::sleep_for(std::chrono::milliseconds(30));
            int out_events;
            struct android_poll_source* out_data;

            while (ALooper_pollAll(0, NULL, &out_events, (void**)&out_data) >= 0) {
                // Process one event
                if (out_data != NULL) { out_data->process(app, out_data); }

                // Exit the app by returning from within the infinite loop
                if (app->destroyRequested != 0) {
                    return -1;
                }
            }
        }
        ANativeWindow_acquire(app->window);
        return 0;
    }

    int init(std::string resDir) {
        flog::warn("Backend init");

        // Get window
        aquireWindow();

        // EGL Init
        {
            _EglDisplay = eglGetDisplay(EGL_DEFAULT_DISPLAY);
            if (_EglDisplay == EGL_NO_DISPLAY)
                __android_log_print(ANDROID_LOG_ERROR, _LogTag, "%s", "eglGetDisplay(EGL_DEFAULT_DISPLAY) returned EGL_NO_DISPLAY");

            if (eglInitialize(_EglDisplay, 0, 0) != EGL_TRUE)
                __android_log_print(ANDROID_LOG_ERROR, _LogTag, "%s", "eglInitialize() returned with an error");

            const EGLint egl_attributes[] = { EGL_BLUE_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_RED_SIZE, 8, EGL_DEPTH_SIZE, 24, EGL_SURFACE_TYPE, EGL_WINDOW_BIT, EGL_NONE };
            EGLint num_configs = 0;
            if (eglChooseConfig(_EglDisplay, egl_attributes, nullptr, 0, &num_configs) != EGL_TRUE)
                __android_log_print(ANDROID_LOG_ERROR, _LogTag, "%s", "eglChooseConfig() returned with an error");
            if (num_configs == 0)
                __android_log_print(ANDROID_LOG_ERROR, _LogTag, "%s", "eglChooseConfig() returned 0 matching config");

            // Get the first matching config
            EGLConfig egl_config;
            eglChooseConfig(_EglDisplay, egl_attributes, &egl_config, 1, &num_configs);
            EGLint egl_format;
            eglGetConfigAttrib(_EglDisplay, egl_config, EGL_NATIVE_VISUAL_ID, &egl_format);
            ANativeWindow_setBuffersGeometry(app->window, 0, 0, egl_format);

            const EGLint egl_context_attributes[] = { EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE };
            _EglContext = eglCreateContext(_EglDisplay, egl_config, EGL_NO_CONTEXT, egl_context_attributes);

            if (_EglContext == EGL_NO_CONTEXT)
                __android_log_print(ANDROID_LOG_ERROR, _LogTag, "%s", "eglCreateContext() returned EGL_NO_CONTEXT");

            _EglSurface = eglCreateWindowSurface(_EglDisplay, egl_config, app->window, NULL);
            eglMakeCurrent(_EglDisplay, _EglSurface, _EglSurface, _EglContext);
        }

        // Setup Dear ImGui context
        IMGUI_CHECKVERSION();
        ImGui::CreateContext();
        ImPlot::CreateContext();
        ImGuiIO& io = ImGui::GetIO();
        (void)io;

        // Disable loading/saving of .ini file from disk.
        // FIXME: Consider using LoadIniSettingsFromMemory() / SaveIniSettingsToMemory() to save in appropriate location for Android.
        io.IniFilename = NULL;

        // Setup Platform/Renderer backends
        ImGui_ImplAndroid_Init(app->window);
        ImGui_ImplOpenGL3_Init("#version 300 es");

        return 0;
    }

    void beginFrame() {
        // Start the Dear ImGui frame
        ImGui_ImplOpenGL3_NewFrame();
        ImGui_ImplAndroid_NewFrame();
        ImGui::NewFrame();
    }

    void render(bool vsync) {
        // Rendering
        ImGui::Render();
        auto dSize = ImGui::GetIO().DisplaySize;
        glViewport(0, 0, dSize.x, dSize.y);
        glClearColor(gui::themeManager.clearColor.x, gui::themeManager.clearColor.y, gui::themeManager.clearColor.z, gui::themeManager.clearColor.w);
        glClear(GL_COLOR_BUFFER_BIT);
        ImGui_ImplOpenGL3_RenderDrawData(ImGui::GetDrawData());
        eglSwapBuffers(_EglDisplay, _EglSurface);
        if (glSleepTime != 0) {
            usleep(glSleepTime * 1000);
        }
    }

    // No screen pos to detect
    void getMouseScreenPos(double& x, double& y) { x = 0; y = 0; }
    void setMouseScreenPos(double x, double y) {}

    int renderLoop() {
        while (true) {
            int out_events;
            struct android_poll_source* out_data;

            while (ALooper_pollAll(0, NULL, &out_events, (void**)&out_data) >= 0) {
                // Process one event
                if (out_data != NULL) { out_data->process(app, out_data); }

                // Exit the app by returning from within the infinite loop
                if (app->destroyRequested != 0) {
                    flog::warn("ASKED TO EXIT");
                    exited = true;

                    // Stop SDR
                    gui::mainWindow.setPlayState(false);
                    return 0;
                }
            }

            if (_EglDisplay == EGL_NO_DISPLAY) { continue; }

            if (!pauseRendering) {
                // Initiate a new frame
                ImGuiIO& io = ImGui::GetIO();
                auto dsize = io.DisplaySize;

                // Poll Unicode characters via JNI
                // FIXME: do not call this every frame because of JNI overhead
                PollUnicodeChars();

                // Open on-screen (soft) input if requested by Dear ImGui
                static bool WantTextInputLast = false;
                if (io.WantTextInput && !WantTextInputLast)
                ShowSoftKeyboardInput();
                WantTextInputLast = io.WantTextInput;

                auto ctm = currentTimeNanos() / 1000;
                // Render
                beginFrame();
                
                if (dsize.x > 0 && dsize.y > 0) {
                    ImGui::SetNextWindowPos(ImVec2(0, 0));
                    ImGui::SetNextWindowSize(ImVec2(dsize.x, dsize.y));
                    gui::mainWindow.draw();
                }
                render();

                ctm = currentTimeNanos() / 1000 - ctm;
                lastDrawTimeBackend = ctm - lastDrawTime; // only glfw time.

            } else {
                std::this_thread::sleep_for(std::chrono::milliseconds(30));
            }
        }

        return 0;
    }

    int end() {
        // Cleanup
        ImGui_ImplOpenGL3_Shutdown();
        ImGui_ImplAndroid_Shutdown();
        ImPlot::DestroyContext();
        ImGui::DestroyContext();

        // Destroy all
        if (_EglDisplay != EGL_NO_DISPLAY) {
            eglMakeCurrent(_EglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            if (_EglContext != EGL_NO_CONTEXT) { eglDestroyContext(_EglDisplay, _EglContext); }
            if (_EglSurface != EGL_NO_SURFACE) { eglDestroySurface(_EglDisplay, _EglSurface); }
            eglTerminate(_EglDisplay);
        }

        _EglDisplay = EGL_NO_DISPLAY;
        _EglContext = EGL_NO_CONTEXT;
        _EglSurface = EGL_NO_SURFACE;

        if (app->window) { ANativeWindow_release(app->window); }

        return 0;
    }

    int ShowSoftKeyboardInput() {
        JavaVM* java_vm = app->activity->vm;
        JNIEnv* java_env = NULL;

        jint jni_return = java_vm->GetEnv((void**)&java_env, JNI_VERSION_1_6);
        if (jni_return == JNI_ERR)
            return -1;

        jni_return = java_vm->AttachCurrentThread(&java_env, NULL);
        if (jni_return != JNI_OK)
            return -2;

        jclass native_activity_clazz = java_env->GetObjectClass(app->activity->clazz);
        if (native_activity_clazz == NULL)
            return -3;

        jmethodID method_id = java_env->GetMethodID(native_activity_clazz, "showSoftInput", "()V");
        if (method_id == NULL)
            return -4;

        java_env->CallVoidMethod(app->activity->clazz, method_id);

        jni_return = java_vm->DetachCurrentThread();
        if (jni_return != JNI_OK)
            return -5;

        return 0;
    }

    int getDeviceFD(int& vid, int& pid, const std::vector<DevVIDPID>& allowedVidPids) {
        JavaVM* java_vm = app->activity->vm;
        JNIEnv* java_env = NULL;

        jint jni_return = java_vm->GetEnv((void**)&java_env, JNI_VERSION_1_6);
        bool attachedHere = false;
        if (jni_return == JNI_EDETACHED) {
            if (java_vm->AttachCurrentThread(&java_env, NULL) != JNI_OK) return -1;
            attachedHere = true;
        } else if (jni_return != JNI_OK) {
            return -1;
        }

        int fd = -1;
        jclass activityClass = java_env->GetObjectClass(app->activity->clazz);
        if (activityClass) {
            jmethodID getFd = java_env->GetMethodID(activityClass, "getUsbDeviceFD", "(II)I");
            if (getFd) {
                for (const auto& vp : allowedVidPids) {
                    jint candidate = java_env->CallIntMethod(app->activity->clazz, getFd,
                        static_cast<jint>(vp.vid), static_cast<jint>(vp.pid));
                    if (java_env->ExceptionCheck()) {
                        java_env->ExceptionClear();
                        break;
                    }
                    if (candidate >= 0) {
                        vid = vp.vid;
                        pid = vp.pid;
                        fd = candidate;
                        break;
                    }
                }
            }
            java_env->DeleteLocalRef(activityClass);
        }

        if (attachedHere) {
            java_vm->DetachCurrentThread();
        }
        return fd;
    }

    // JNI bridge to the Android CDC-ACM CAT transport implemented by MainActivity.
    static JNIEnv* attachJavaThread(JavaVM* vm, bool& attachedHere) {
        JNIEnv* env = nullptr;
        jint status = vm->GetEnv((void**)&env, JNI_VERSION_1_6);
        attachedHere = false;
        if (status == JNI_EDETACHED) {
            if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return nullptr;
            attachedHere = true;
        } else if (status != JNI_OK) {
            return nullptr;
        }
        return env;
    }

    std::string malachiteUsbDiagnostics() {
        JavaVM* vm = app->activity->vm;
        bool attached = false;
        JNIEnv* env = attachJavaThread(vm, attached);
        if (!env) return "JNI attach failed";
        std::string result = "USB diagnostic unavailable";
        jclass cls = env->GetObjectClass(app->activity->clazz);
        if (cls) {
            jmethodID method = env->GetMethodID(cls, "getMalachiteUsbDiagnostics", "()Ljava/lang/String;");
            if (method) {
                auto value = static_cast<jstring>(env->CallObjectMethod(app->activity->clazz, method));
                if (value) {
                    const char* chars = env->GetStringUTFChars(value, nullptr);
                    if (chars) { result = chars; env->ReleaseStringUTFChars(value, chars); }
                    env->DeleteLocalRef(value);
                }
            }
            if (env->ExceptionCheck()) { env->ExceptionClear(); result = "JNI diagnostic call failed"; }
            env->DeleteLocalRef(cls);
        }
        if (attached) vm->DetachCurrentThread();
        return result;
    }

    int malachiteUsbRefresh() {
        JavaVM* vm = app->activity->vm;
        bool attached = false;
        JNIEnv* env = attachJavaThread(vm, attached);
        if (!env) return -2;
        int result = -2;
        jclass cls = env->GetObjectClass(app->activity->clazz);
        if (cls) {
            jmethodID method = env->GetMethodID(cls, "refreshMalachiteUsb", "()I");
            if (method) result = env->CallIntMethod(app->activity->clazz, method);
            if (env->ExceptionCheck()) { env->ExceptionClear(); result = -2; }
            env->DeleteLocalRef(cls);
        }
        if (attached) vm->DetachCurrentThread();
        return result;
    }

    int malachiteCatOpen(int baudRate) {
        JavaVM* vm = app->activity->vm;
        bool attached = false;
        JNIEnv* env = attachJavaThread(vm, attached);
        if (!env) return -1;
        int result = -1;
        jclass cls = env->GetObjectClass(app->activity->clazz);
        if (cls) {
            jmethodID method = env->GetMethodID(cls, "openMalachiteCat", "(I)I");
            if (method) result = env->CallIntMethod(app->activity->clazz, method, baudRate);
            if (env->ExceptionCheck()) { env->ExceptionClear(); result = -1; }
            env->DeleteLocalRef(cls);
        }
        if (attached) vm->DetachCurrentThread();
        return result;
    }

    int malachiteCatWrite(const uint8_t* data, int length) {
        if (!data || length <= 0 || length > 4096) return -1;
        JavaVM* vm = app->activity->vm;
        bool attached = false;
        JNIEnv* env = attachJavaThread(vm, attached);
        if (!env) return -1;
        int result = -1;
        jclass cls = env->GetObjectClass(app->activity->clazz);
        if (cls) {
            jmethodID method = env->GetMethodID(cls, "writeMalachiteCat", "([B)I");
            if (method) {
                jbyteArray bytes = env->NewByteArray(length);
                if (bytes) {
                    env->SetByteArrayRegion(bytes, 0, length, reinterpret_cast<const jbyte*>(data));
                    result = env->CallIntMethod(app->activity->clazz, method, bytes);
                    env->DeleteLocalRef(bytes);
                }
            }
            if (env->ExceptionCheck()) { env->ExceptionClear(); result = -1; }
            env->DeleteLocalRef(cls);
        }
        if (attached) vm->DetachCurrentThread();
        return result;
    }

    int malachiteCatRead(uint8_t* data, int capacity) {
        if (!data || capacity <= 0 || capacity > 4096) return -1;
        JavaVM* vm = app->activity->vm;
        bool attached = false;
        JNIEnv* env = attachJavaThread(vm, attached);
        if (!env) return -1;
        int result = -1;
        jclass cls = env->GetObjectClass(app->activity->clazz);
        if (cls) {
            jmethodID method = env->GetMethodID(cls, "readMalachiteCat", "(I)[B");
            if (method) {
                auto bytes = static_cast<jbyteArray>(env->CallObjectMethod(app->activity->clazz, method, capacity));
                if (bytes) {
                    jsize count = env->GetArrayLength(bytes);
                    if (count > capacity) count = capacity;
                    if (count > 0) env->GetByteArrayRegion(bytes, 0, count, reinterpret_cast<jbyte*>(data));
                    result = static_cast<int>(count);
                    env->DeleteLocalRef(bytes);
                } else {
                    result = 0;
                }
            }
            if (env->ExceptionCheck()) { env->ExceptionClear(); result = -1; }
            env->DeleteLocalRef(cls);
        }
        if (attached) vm->DetachCurrentThread();
        return result;
    }

    void malachiteCatClose() {
        JavaVM* vm = app->activity->vm;
        bool attached = false;
        JNIEnv* env = attachJavaThread(vm, attached);
        if (!env) return;
        jclass cls = env->GetObjectClass(app->activity->clazz);
        if (cls) {
            jmethodID method = env->GetMethodID(cls, "closeMalachiteCat", "()V");
            if (method) env->CallVoidMethod(app->activity->clazz, method);
            if (env->ExceptionCheck()) env->ExceptionClear();
            env->DeleteLocalRef(cls);
        }
        if (attached) vm->DetachCurrentThread();
    }

    // CAT replies are terminated by ';'. Read in bounded chunks so a
    // missing radio response cannot hang the SDR++ control thread forever.
    static std::mutex malachiteCatMutex;
    static bool malachiteCatCommand(const char* command, std::string& response, int timeoutMs = 1500) {
        if (!command) return false;
        std::lock_guard<std::mutex> lock(malachiteCatMutex);
        const int length = static_cast<int>(std::strlen(command));
        if (malachiteCatWrite(reinterpret_cast<const uint8_t*>(command), length) != length) return false;

        response.clear();
        const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeoutMs);
        uint8_t buffer[128];
        while (std::chrono::steady_clock::now() < deadline) {
            const int count = malachiteCatRead(buffer, sizeof(buffer));
            if (count < 0) return false;
            if (count > 0) {
                response.append(reinterpret_cast<const char*>(buffer), count);
                const auto end = response.find(';');
                if (end != std::string::npos) {
                    response.resize(end + 1);
                    return true;
                }
                if (response.size() > 1024) return false;
            } else {
                // UsbDeviceConnection bulkTransfer may return immediately on
                // timeout; back off instead of busy-spinning for 1.5 seconds.
                std::this_thread::sleep_for(std::chrono::milliseconds(2));
            }
        }
        return false;
    }

    bool malachiteCatGetId(std::string& id) {
        std::string response;
        if (!malachiteCatCommand("ID;", response)) return false;
        if (response.rfind("ID", 0) != 0) return false;
        id = response.substr(0, response.size() - 1);
        return true;
    }

    bool malachiteCatGetFrequency(uint64_t& frequencyHz) {
        std::string response;
        if (!malachiteCatCommand("FA;", response)) return false;
        if (response.size() != 14 || response.compare(0, 2, "FA") != 0 || response.back() != ';') return false;
        const std::string digits = response.substr(2, 11);
        char* end = nullptr;
        const unsigned long long value = std::strtoull(digits.c_str(), &end, 10);
        if (!end || end == digits.c_str() || *end != '\0' || value == 0) return false;
        frequencyHz = static_cast<uint64_t>(value);
        return true;
    }

    bool malachiteCatSetFrequency(uint64_t frequencyHz) {
        if (frequencyHz == 0 || frequencyHz > 99999999999ULL) return false;
        char command[16];
        std::snprintf(command, sizeof(command), "FA%011llu;", static_cast<unsigned long long>(frequencyHz));
        std::string response;
        if (!malachiteCatCommand(command, response)) return false;
        if (response != command) return false;
        uint64_t confirmed = 0;
        return malachiteCatGetFrequency(confirmed) && confirmed == frequencyHz;
    }

    // DSP3 IQ is a USB Audio Class isochronous stream. Android's AudioRecord
    // path duplicates mono channels on this device; use the USBFS isochronous
    // endpoint directly, as validated by the RC4FE Inspector v4.
    struct MalachiteUsbFsState {
        int fd = -1;
        unsigned int iface = 5;       // USB interface ID, not descriptor-list index
        unsigned int endpoint = 0x82; // DSP3 IQ IN
        bool claimed = false;
        bool detached = false;
        std::mutex mutex;
    };
    static MalachiteUsbFsState malachiteUsbFs;

    static int malachiteGetUsbFd() {
        JavaVM* vm = app->activity->vm;
        bool attached = false;
        JNIEnv* env = attachJavaThread(vm, attached);
        if (!env) return -1;
        int result = -1;
        jclass cls = env->GetObjectClass(app->activity->clazz);
        if (cls) {
            jmethodID method = env->GetMethodID(cls, "getUsbDeviceFD", "(II)I");
            if (method) result = env->CallIntMethod(app->activity->clazz, method, 0xffff, 0x0737);
            if (env->ExceptionCheck()) { env->ExceptionClear(); result = -1; }
            env->DeleteLocalRef(cls);
        }
        if (attached) vm->DetachCurrentThread();
        return result;
    }

    static void malachiteUsbFsCloseLocked() {
        if (malachiteUsbFs.fd < 0) return;
        usbdevfs_setinterface setting{};
        setting.interface = malachiteUsbFs.iface;
        setting.altsetting = 0;
        if (malachiteUsbFs.claimed) {
            ioctl(malachiteUsbFs.fd, USBDEVFS_SETINTERFACE, &setting);
            ioctl(malachiteUsbFs.fd, USBDEVFS_RELEASEINTERFACE, &malachiteUsbFs.iface);
        }
        if (malachiteUsbFs.detached) {
            usbdevfs_ioctl op{};
            op.ifno = static_cast<int>(malachiteUsbFs.iface);
            op.ioctl_code = USBDEVFS_CONNECT;
            ioctl(malachiteUsbFs.fd, USBDEVFS_IOCTL, &op);
        }
        close(malachiteUsbFs.fd);
        malachiteUsbFs.fd = -1;
        malachiteUsbFs.claimed = false;
        malachiteUsbFs.detached = false;
    }

    int malachiteIqOpen(int sampleRate) {
        if (sampleRate != 192000) return -1;
        std::lock_guard<std::mutex> lock(malachiteUsbFs.mutex);
        malachiteUsbFsCloseLocked();

        const int androidFd = malachiteGetUsbFd();
        if (androidFd < 0) return -20;
        const int fd = dup(androidFd);
        if (fd < 0) return -21;
        malachiteUsbFs.fd = fd;

        unsigned int iface = malachiteUsbFs.iface;
        if (ioctl(fd, USBDEVFS_CLAIMINTERFACE, &iface) < 0) {
            const int claimError = errno;
            if (claimError != EBUSY) {
                malachiteUsbFsCloseLocked();
                return -22;
            }
            usbdevfs_ioctl op{};
            op.ifno = static_cast<int>(iface);
            op.ioctl_code = USBDEVFS_DISCONNECT;
            if (ioctl(fd, USBDEVFS_IOCTL, &op) < 0) {
                malachiteUsbFsCloseLocked();
                return -23;
            }
            malachiteUsbFs.detached = true;
            if (ioctl(fd, USBDEVFS_CLAIMINTERFACE, &iface) < 0) {
                malachiteUsbFsCloseLocked();
                return -24;
            }
        }
        malachiteUsbFs.claimed = true;

        usbdevfs_setinterface setting{};
        setting.interface = iface;
        setting.altsetting = 1;
        if (ioctl(fd, USBDEVFS_SETINTERFACE, &setting) < 0) {
            malachiteUsbFsCloseLocked();
            return -25;
        }
        flog::info("Malachite DSP3 USBFS IQ opened: IF id=5 alt=1 EP=0x82, 192 kHz");
        return 0;
    }

    int malachiteIqRead(int16_t* samples, int maxShorts) {
        if (!samples || maxShorts < 2 || maxShorts > 16384) return -1;
        std::lock_guard<std::mutex> lock(malachiteUsbFs.mutex);
        if (malachiteUsbFs.fd < 0 || !malachiteUsbFs.claimed) return -20;

        constexpr int packets = 8;
        constexpr int packetSize = 768;
        constexpr int transferBytes = packets * packetSize;
        auto* urb = static_cast<usbdevfs_urb*>(
            std::calloc(1, sizeof(usbdevfs_urb) + packets * sizeof(usbdevfs_iso_packet_desc)));
        if (!urb) return -26;
        std::vector<uint8_t> buffer(transferBytes);
        urb->type = USBDEVFS_URB_TYPE_ISO;
        urb->endpoint = static_cast<unsigned char>(malachiteUsbFs.endpoint);
        urb->flags = USBDEVFS_URB_ISO_ASAP;
        urb->buffer = buffer.data();
        urb->buffer_length = transferBytes;
        urb->number_of_packets = packets;
        for (int i = 0; i < packets; ++i) urb->iso_frame_desc[i].length = packetSize;

        if (ioctl(malachiteUsbFs.fd, USBDEVFS_SUBMITURB, urb) < 0) {
            const int e = errno;
            std::free(urb);
            return -100 - e;
        }

        pollfd pfd{malachiteUsbFs.fd, POLLOUT, 0};
        int ready;
        do { ready = poll(&pfd, 1, 1500); } while (ready < 0 && errno == EINTR);
        const bool transferTimedOut = ready <= 0;
        if (transferTimedOut) {
            ioctl(malachiteUsbFs.fd, USBDEVFS_DISCARDURB, urb);
            // REAPURB is blocking here: keep both URB and its buffer alive
            // until the kernel confirms that the cancelled transfer is done.
        }

        void* completed = nullptr;
        int reap;
        do { reap = ioctl(malachiteUsbFs.fd, USBDEVFS_REAPURB, &completed); }
        while (reap < 0 && errno == EINTR);
        if (reap < 0 || completed != urb) {
            std::free(urb);
            return -28;
        }

        if (transferTimedOut) { std::free(urb); return -27; }

        int shortsWritten = 0;
        for (int p = 0; p < packets && shortsWritten + 1 < maxShorts; ++p) {
            const auto& desc = urb->iso_frame_desc[p];
            if (desc.status != 0 || desc.actual_length < 4) continue;
            const uint8_t* src = buffer.data() + p * packetSize;
            const int available = static_cast<int>(desc.actual_length) & ~3;
            for (int offset = 0; offset < available && shortsWritten + 1 < maxShorts; offset += 2) {
                samples[shortsWritten++] = static_cast<int16_t>(
                    static_cast<uint16_t>(src[offset]) |
                    (static_cast<uint16_t>(src[offset + 1]) << 8));
            }
        }
        std::free(urb);
        const int result = shortsWritten - (shortsWritten % 2);
        return result > 0 ? result : -29;
    }

    void malachiteIqClose() {
        std::lock_guard<std::mutex> lock(malachiteUsbFs.mutex);
        malachiteUsbFsCloseLocked();
    }

    // Unfortunately, the native KeyEvent implementation has no getUnicodeChar() function.
    // Therefore, we implement the processing of KeyEvents in MainActivity.kt and poll
    // the resulting Unicode characters here via JNI and send them to Dear ImGui.
    int PollUnicodeChars() {
        JavaVM* java_vm = app->activity->vm;
        JNIEnv* java_env = NULL;

        jint jni_return = java_vm->GetEnv((void**)&java_env, JNI_VERSION_1_6);
        if (jni_return == JNI_ERR)
            return -1;

        jni_return = java_vm->AttachCurrentThread(&java_env, NULL);
        if (jni_return != JNI_OK)
            return -2;

        jclass native_activity_clazz = java_env->GetObjectClass(app->activity->clazz);
        if (native_activity_clazz == NULL)
            return -3;

        jmethodID method_id = java_env->GetMethodID(native_activity_clazz, "pollUnicodeChar", "()I");
        if (method_id == NULL)
            return -4;

        // Send the actual characters to Dear ImGui
        ImGuiIO& io = ImGui::GetIO();
        jint unicode_character;
        while ((unicode_character = java_env->CallIntMethod(app->activity->clazz, method_id)) != 0)
            io.AddInputCharacter(unicode_character);

        jni_return = java_vm->DetachCurrentThread();
        if (jni_return != JNI_OK)
            return -5;

        return 0;
    }

    std::string callStringGetter(const std::string &methodName) {
        JavaVM* java_vm = app->activity->vm;
        JNIEnv* java_env = NULL;

        jint jni_return = java_vm->GetEnv((void**)&java_env, JNI_VERSION_1_6);
        if (jni_return == JNI_ERR)
            throw std::runtime_error("Could not get JNI environment");

        jni_return = java_vm->AttachCurrentThread(&java_env, NULL);
        if (jni_return != JNI_OK)
            throw std::runtime_error("Could not attach to thread");

        jclass native_activity_clazz = java_env->GetObjectClass(app->activity->clazz);
        if (native_activity_clazz == NULL)
            throw std::runtime_error("Could not get MainActivity class");

        jmethodID method_id = java_env->GetMethodID(native_activity_clazz, methodName.c_str(), "()Ljava/lang/String;");
        if (method_id == NULL)
            throw std::runtime_error("Could not get method ID");

        jstring jstr = (jstring)java_env->CallObjectMethod(app->activity->clazz, method_id);

        const char* _str = java_env->GetStringUTFChars(jstr, NULL);
        std::string str(_str);
        java_env->ReleaseStringUTFChars(jstr, _str);

        jni_return = java_vm->DetachCurrentThread();
        if (jni_return != JNI_OK)
            throw std::runtime_error("Could not detach from thread");


        return str;
    }

    std::string getAppFilesDir() {
        return callStringGetter("getAppDir");
    }

    std::string getBatteryLevel() {
        return callStringGetter("getBatteryLevel");
    }

    std::string getCacheDir() {
        return callStringGetter("getThisCacheDir");
    }

    std::string getDisplayDensityStr() {
        return callStringGetter("getDisplayDensityStr");
    }

    std::string getAudioSinkIds() {
        return callStringGetter("getAudioSinkIds");
    }

    std::string getAudioSourceIds() {
        return callStringGetter("getAudioSourceIds");
    }

    std::string scanAudioDevices() {
        return callStringGetter("scanAudioDevices");
    }

    std::string startBtSco() {
        return callStringGetter("startBtSco");
    }

    std::string stopBtSco() {
        return callStringGetter("stopBtSco");
    }

    const std::vector<DevVIDPID> AIRSPY_VIDPIDS = {
        { 0x1d50, 0x60a1 }
    };

    const std::vector<DevVIDPID> AIRSPYHF_VIDPIDS = {
        { 0x03EB, 0x800C }
    };

    const std::vector<DevVIDPID> HACKRF_VIDPIDS = {
        { 0x1d50, 0x604b },
        { 0x1d50, 0x6089 },
        { 0x1d50, 0xcc15 }
    };

    const std::vector<DevVIDPID> HYDRASDR_VIDPIDS = {
        { 0x1d50, 0x60a1 },
        { 0x38af, 0x0001 }
    };

    const std::vector<DevVIDPID> MALACHITE_VIDPIDS = {
        { 0xffff, 0x0737 }
    };

    const std::vector<DevVIDPID> RTL_SDR_VIDPIDS = {
        { 0x0bda, 0x2832 },
        { 0x0bda, 0x2838 },
        { 0x0413, 0x6680 },
        { 0x0413, 0x6f0f },
        { 0x0458, 0x707f },
        { 0x0ccd, 0x00a9 },
        { 0x0ccd, 0x00b3 },
        { 0x0ccd, 0x00b4 },
        { 0x0ccd, 0x00b5 },
        { 0x0ccd, 0x00b7 },
        { 0x0ccd, 0x00b8 },
        { 0x0ccd, 0x00b9 },
        { 0x0ccd, 0x00c0 },
        { 0x0ccd, 0x00c6 },
        { 0x0ccd, 0x00d3 },
        { 0x0ccd, 0x00d7 },
        { 0x0ccd, 0x00e0 },
        { 0x1554, 0x5020 },
        { 0x15f4, 0x0131 },
        { 0x15f4, 0x0133 },
        { 0x185b, 0x0620 },
        { 0x185b, 0x0650 },
        { 0x185b, 0x0680 },
        { 0x1b80, 0xd393 },
        { 0x1b80, 0xd394 },
        { 0x1b80, 0xd395 },
        { 0x1b80, 0xd397 },
        { 0x1b80, 0xd398 },
        { 0x1b80, 0xd39d },
        { 0x1b80, 0xd3a4 },
        { 0x1b80, 0xd3a8 },
        { 0x1b80, 0xd3af },
        { 0x1b80, 0xd3b0 },
        { 0x1d19, 0x1101 },
        { 0x1d19, 0x1102 },
        { 0x1d19, 0x1103 },
        { 0x1d19, 0x1104 },
        { 0x1f4d, 0xa803 },
        { 0x1f4d, 0xb803 },
        { 0x1f4d, 0xc803 },
        { 0x1f4d, 0xd286 },
        { 0x1f4d, 0xd803 }
    };
}


extern "C" {
    void android_main(struct android_app* app) {
        // Save app instance
        app->onAppCmd = backend::handleAppCmd;
        app->onInputEvent = backend::handleInputEvent;
        backend::app = app;


//        doDecode("/data/data/org.sdrpp.sdrpp/cache/sdrpp_ft8_mshv.wav.101");


        // Check if this is the first time we run or not
        if (backend::initialized) {
            flog::warn("android_main called again");
            backend::doPartialInit();
            backend::pauseRendering = false;
            backend::renderLoop();
            return;
        }
        backend::initialized = true;

        // Grab files dir
        std::string appdir = backend::getAppFilesDir();

        // Call main
        char* rootpath = new char[appdir.size() + 1];
        strcpy(rootpath, appdir.c_str());

        auto cacheDir = backend::getCacheDir();
        char* cacheDirPath = new char[cacheDir.size() + 1];
        strcpy(cacheDirPath, cacheDir.c_str());

        float displayDensity = atof(backend::getDisplayDensityStr().c_str());
        flog::info("Display density: %f", displayDensity);
        if (displayDensity != 0.0f) {
            displaymenu::displayDensity = displayDensity;
        }

        char* dummy[] = { "", "-r", rootpath, "-x", cacheDirPath };
        sdrpp_main(5, dummy);
    }



}
