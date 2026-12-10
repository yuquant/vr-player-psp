#pragma once

#include <jni.h>
#include <string>

// Source FOV of the dual-fisheye lenses: the full angle across the image circle.
// The "190-FISHEYE" mode string is only a historical identifier (Java probes,
// prefs and logs all key off it), so the number lives here instead: change these
// two values and the projection mesh, the fragment-shader half-FOV uniform and
// the equirect-layer fallback all follow.
constexpr float kOsvFisheyeFovDeg = 195.f;
constexpr float kQ3uFisheyeFovDeg = 200.f;
constexpr float kOsvFisheyeHalfFovRad = kOsvFisheyeFovDeg * 0.5f * 0.017453292519943295f;
constexpr float kQ3uFisheyeHalfFovRad = kQ3uFisheyeFovDeg * 0.5f * 0.017453292519943295f;

struct Options {
    std::string GraphicsPlugin{"OpenGLES"};

    std::string FormFactor{"Hmd"};

    std::string ViewConfiguration{"Stereo"};

    std::string EnvironmentBlendMode{"Opaque"};

    std::string AppSpace{"Local"};

    // 190-FISHEYE: dual-track circular fisheye (Osmo 360 VR180 / .osv), FOV = kOsvFisheyeFovDeg
    // 200-FISHEYE-TB: single-track top-bottom dual fisheye (QooCam 3 Ultra raw)
    // SBS-ERP-VR180: side-by-side equirectangular VR180 (MP4/JPEG W≈2H)
    // 2D: flat panel for other MP4/JPEG aspect ratios
    std::string VideoMode{"190-FISHEYE"};

    std::string VideoFileName;
    int VideoFd{-1};
    // Still-photo browse (VrActivity.photoMode). Read once in main.cpp; the eye-buffer
    // size depends on it because stills get panel-native resolution (see CreateSwapchains).
    bool PhotoMode{false};
    JavaVM* Vm{nullptr};
    jobject Activity{nullptr};

    struct {
        XrFormFactor FormFactor{XR_FORM_FACTOR_HEAD_MOUNTED_DISPLAY};

        XrViewConfigurationType ViewConfigType{XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO};

        XrEnvironmentBlendMode EnvironmentBlendMode{XR_ENVIRONMENT_BLEND_MODE_OPAQUE};
    } Parsed;
};
