// Copyright (c) 2017-2022, The Khronos Group Inc.
//
// SPDX-License-Identifier: Apache-2.0

#include "pch.h"
#include "common.h"
#include "options.h"
#include "platformdata.h"
#include "platformplugin.h"
#include "graphicsplugin.h"
#include "openxr_program.h"
#include <chrono>

void ShowHelp() {
    Log::Write(Log::Level::Info, "adb shell setprop debug.xr.graphicsPlugin OpenGLES|Vulkan");
    Log::Write(Log::Level::Info, "adb shell setprop debug.xr.formFactor Hmd|Handheld");
    Log::Write(Log::Level::Info, "adb shell setprop debug.xr.viewConfiguration Stereo|Mono");
    Log::Write(Log::Level::Info, "adb shell setprop debug.xr.blendMode Opaque|Additive|AlphaBlend");
}

bool UpdateOptionsFromSystemProperties(Options& options) {
    char value[PROP_VALUE_MAX] = {};
    if (__system_property_get("debug.xr.graphicsPlugin", value) != 0) {
        options.GraphicsPlugin = value;
    }
    if (options.GraphicsPlugin.empty()) {
        Log::Write(Log::Level::Warning, "GraphicsPlugin Default OpenGLES");
        options.GraphicsPlugin = "OpenGLES";
    }
    return true;
}

struct AndroidAppState {
    ANativeWindow* NativeWindow = nullptr;
    bool Resumed = false;
};

static void CallExitToLauncher(ANativeActivity* activity) {
    if (!activity || !activity->vm || !activity->clazz) return;
    JNIEnv* env = nullptr;
    bool attached = false;
    if (activity->vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (activity->vm->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) return;
        attached = true;
    }
    jclass cls = env->GetObjectClass(activity->clazz);
    if (cls) {
        jmethodID mid = env->GetMethodID(cls, "exitToLauncher", "()V");
        if (mid) {
            env->CallVoidMethod(activity->clazz, mid);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            }
            Log::Write(Log::Level::Info, "exitToLauncher invoked");
        } else {
            Log::Write(Log::Level::Error, "exitToLauncher method not found");
            env->ExceptionClear();
            ANativeActivity_finish(activity);
        }
        env->DeleteLocalRef(cls);
    }
    if (attached) {
        activity->vm->DetachCurrentThread();
    }
}

static void PumpEvents(android_app* app) {
    for (;;) {
        int events;
        struct android_poll_source* source;
        // NDK 27 marks ALooper_pollAll unavailable (it may ignore wakes).
        // In this drain loop pollOnce is equivalent: one event per iteration.
        if (ALooper_pollOnce(0, nullptr, &events, (void**)&source) < 0) {
            break;
        }
        if (source != nullptr) {
            source->process(app, source);
        }
    }
}

static void app_handle_cmd(struct android_app* app, int32_t cmd) {
    AndroidAppState* appState = (AndroidAppState*)app->userData;
    switch (cmd) {
        case APP_CMD_START:
            Log::Write(Log::Level::Info, "    APP_CMD_START / onStart()");
            break;
        case APP_CMD_RESUME:
            Log::Write(Log::Level::Info, "    APP_CMD_RESUME / onResume()");
            appState->Resumed = true;
            break;
        case APP_CMD_PAUSE:
            Log::Write(Log::Level::Info, "    APP_CMD_PAUSE / onPause()");
            appState->Resumed = false;
            break;
        case APP_CMD_STOP:
            Log::Write(Log::Level::Info, "    APP_CMD_STOP / onStop()");
            break;
        case APP_CMD_DESTROY:
            Log::Write(Log::Level::Info, "    APP_CMD_DESTROY / onDestroy()");
            appState->NativeWindow = NULL;
            break;
        case APP_CMD_INIT_WINDOW:
            Log::Write(Log::Level::Info, "    APP_CMD_INIT_WINDOW / surfaceCreated()");
            appState->NativeWindow = app->window;
            break;
        case APP_CMD_TERM_WINDOW:
            Log::Write(Log::Level::Info, "    APP_CMD_TERM_WINDOW / surfaceDestroyed()");
            appState->NativeWindow = NULL;
            break;
    }
}

static void SetNativeLoopRunning(JNIEnv* env, jobject activity, bool running) {
    if (!env || !activity) return;
    jclass cls = env->GetObjectClass(activity);
    if (!cls) return;
    // Prefer static on VrActivity class.
    jclass vrCls = env->FindClass("com/vrcam/osvplayer/VrActivity");
    if (vrCls) {
        jmethodID mid = env->GetStaticMethodID(vrCls, "setNativeLoopRunning", "(Z)V");
        if (mid) {
            env->CallStaticVoidMethod(vrCls, mid, running ? JNI_TRUE : JNI_FALSE);
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
        env->DeleteLocalRef(vrCls);
    } else if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    env->DeleteLocalRef(cls);
}

void android_main(struct android_app* app) {
    try {
        JNIEnv* Env;
        app->activity->vm->AttachCurrentThread(&Env, nullptr);
        SetNativeLoopRunning(Env, app->activity->clazz, true);

        AndroidAppState appState = {};
        app->userData = &appState;
        app->onAppCmd = app_handle_cmd;

        std::shared_ptr<Options> options = std::make_shared<Options>();
        if (!UpdateOptionsFromSystemProperties(*options)) {
            SetNativeLoopRunning(Env, app->activity->clazz, false);
            app->activity->vm->DetachCurrentThread();
            return;
        }

        jclass activityClass = Env->GetObjectClass(app->activity->clazz);
        jmethodID getPath = Env->GetMethodID(activityClass, "getVideoPath", "()Ljava/lang/String;");
        jmethodID getFd = Env->GetMethodID(activityClass, "getVideoFd", "()I");
        jmethodID getMode = Env->GetMethodID(activityClass, "getVideoMode", "()Ljava/lang/String;");
        jmethodID getPhotoMode = Env->GetMethodID(activityClass, "isPhotoMode", "()Z");
        if (getPath) {
            jstring jpath = (jstring)Env->CallObjectMethod(app->activity->clazz, getPath);
            if (jpath) {
                const char* cpath = Env->GetStringUTFChars(jpath, nullptr);
                if (cpath && cpath[0] != '\0') {
                    options->VideoFileName = cpath;
                }
                Env->ReleaseStringUTFChars(jpath, cpath);
            }
        }
        if (getFd) {
            options->VideoFd = Env->CallIntMethod(app->activity->clazz, getFd);
        }
        if (getMode) {
            jstring jmode = (jstring)Env->CallObjectMethod(app->activity->clazz, getMode);
            if (jmode) {
                const char* cmode = Env->GetStringUTFChars(jmode, nullptr);
                if (cmode && cmode[0] != '\0') {
                    options->VideoMode = cmode;
                }
                Env->ReleaseStringUTFChars(jmode, cmode);
                Env->DeleteLocalRef(jmode);
            }
        }
        options->Vm = app->activity->vm;
        options->Activity = Env->NewGlobalRef(app->activity->clazz);
        if (getPhotoMode) {
            options->PhotoMode = Env->CallBooleanMethod(app->activity->clazz, getPhotoMode) == JNI_TRUE;
            if (Env->ExceptionCheck()) {
                Env->ExceptionClear();
                options->PhotoMode = false;
            }
        }
        Log::Write(Log::Level::Error,
                   Fmt("video path=%s fd=%d mode=%s photo=%d", options->VideoFileName.c_str(),
                       options->VideoFd, options->VideoMode.c_str(), options->PhotoMode ? 1 : 0));

        std::shared_ptr<PlatformData> data = std::make_shared<PlatformData>();
        data->applicationVM = app->activity->vm;
        data->applicationActivity = app->activity->clazz;

        bool requestRestart = false;
        bool exitRenderLoop = false;

        std::shared_ptr<IPlatformPlugin> platformPlugin = CreatePlatformPlugin(options, data);
        std::shared_ptr<IGraphicsPlugin> graphicsPlugin = CreateGraphicsPlugin(options, platformPlugin);
        std::shared_ptr<IOpenXrProgram> program = CreateOpenXrProgram(options, platformPlugin, graphicsPlugin);

        PFN_xrInitializeLoaderKHR initializeLoader = nullptr;
        if (XR_SUCCEEDED(xrGetInstanceProcAddr(XR_NULL_HANDLE, "xrInitializeLoaderKHR", (PFN_xrVoidFunction*)(&initializeLoader)))) {
            XrLoaderInitInfoAndroidKHR loaderInitInfoAndroid;
            memset(&loaderInitInfoAndroid, 0, sizeof(loaderInitInfoAndroid));
            loaderInitInfoAndroid.type = XR_TYPE_LOADER_INIT_INFO_ANDROID_KHR;
            loaderInitInfoAndroid.next = NULL;
            loaderInitInfoAndroid.applicationVM = app->activity->vm;
            loaderInitInfoAndroid.applicationContext = app->activity->clazz;
            initializeLoader((const XrLoaderInitInfoBaseHeaderKHR*)&loaderInitInfoAndroid);
        }

        // Quest: creating the XR session before onResume makes the compositor
        // reject focus ("Activity is not yet in the ready state") and the
        // activity is immediately paused — looks like a crash/flash-exit.
        Log::Write(Log::Level::Info, "waiting for activity resume before XR session");
        while (app->destroyRequested == 0 && !appState.Resumed) {
            int events;
            struct android_poll_source* source;
            // NDK 27: pollOnce is the supported API; this loop processes one
            // event at a time and re-checks destroyRequested/Resumed each pass.
            if (ALooper_pollOnce(-1, nullptr, &events, (void**)&source) < 0) {
                break;
            }
            if (source != nullptr) {
                source->process(app, source);
            }
        }
        if (app->destroyRequested != 0) {
            SetNativeLoopRunning(Env, app->activity->clazz, false);
            app->activity->vm->DetachCurrentThread();
            return;
        }
        Log::Write(Log::Level::Info, "activity resumed — creating XR session");

        program->CreateInstance();
        program->InitializeSystem();
        program->InitializeSession();
        program->CreateSwapchains();
        if (!program->StartPlayer()) {
            Log::Write(Log::Level::Error, "StartPlayer failed — finishing activity");
            ANativeActivity_finish(app->activity);
        }

        bool activityFinishRequested = false;
        bool xrTornDown = false;
        auto exitSince = std::chrono::steady_clock::time_point{};
        while (app->destroyRequested == 0) {
            PumpEvents(app);

            if (program) {
                program->PollEvents(&exitRenderLoop, &requestRestart);
            }

            if (exitRenderLoop && !requestRestart && !activityFinishRequested) {
                const bool userExit = program && program->IsUserExitRequested();
                if (program) {
                    program->RequestExitPlayback();
                }
                // Free XR/GL (esp. equirect swapchains) before returning to the
                // 2D launcher — otherwise same-process UI ANRs under memory pressure.
                if (!xrTornDown) {
                    Log::Write(Log::Level::Info, "tearing down XR/GL before launcher resume");
                    program.reset();
                    graphicsPlugin.reset();
                    platformPlugin.reset();
                    xrTornDown = true;
                }
                if (userExit) {
                    CallExitToLauncher(app->activity);
                } else {
                    Log::Write(Log::Level::Info, "XR session exiting without user request");
                    ANativeActivity_finish(app->activity);
                }
                activityFinishRequested = true;
                exitSince = std::chrono::steady_clock::now();
            }

            // B pressed while session still "running": start teardown immediately.
            if (program && program->IsUserExitRequested() && !activityFinishRequested) {
                exitRenderLoop = true;
                requestRestart = false;
                continue;
            }

            if (activityFinishRequested) {
                const auto elapsedMs = std::chrono::duration_cast<std::chrono::milliseconds>(
                    std::chrono::steady_clock::now() - exitSince).count();
                if (elapsedMs > 1500 && app->destroyRequested == 0) {
                    Log::Write(Log::Level::Error, "force finish after exit timeout");
                    ANativeActivity_finish(app->activity);
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(50));
                continue;
            }

            if (!program || !appState.Resumed || !program->IsSessionRunning()) {
                std::this_thread::sleep_for(std::chrono::milliseconds(50));
                continue;
            }

            program->PollActions();
            // PollActions may have requested exit (B) — skip another heavy frame.
            if (program->IsUserExitRequested()) {
                exitRenderLoop = true;
                requestRestart = false;
                continue;
            }
            program->RenderFrame();
        }
        if (!xrTornDown) {
            program.reset();
            graphicsPlugin.reset();
            platformPlugin.reset();
        }
        SetNativeLoopRunning(Env, app->activity->clazz, false);
        app->activity->vm->DetachCurrentThread();
    } catch (const std::exception& ex) {
        Log::Write(Log::Level::Error, ex.what());
        try {
            JNIEnv* env = nullptr;
            if (app && app->activity && app->activity->vm &&
                app->activity->vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) {
                SetNativeLoopRunning(env, app->activity->clazz, false);
            }
        } catch (...) {
        }
    } catch (...) {
        Log::Write(Log::Level::Error, "Unknown Error");
        try {
            JNIEnv* env = nullptr;
            if (app && app->activity && app->activity->vm &&
                app->activity->vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) {
                SetNativeLoopRunning(env, app->activity->clazz, false);
            }
        } catch (...) {
        }
    }
}
