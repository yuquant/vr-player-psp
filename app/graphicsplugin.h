// Copyright (c) 2017-2022 The Khronos Group Inc
//
// SPDX-License-Identifier: Apache-2.0

#pragma once

#include "player.h"
#include <android/native_window.h>

struct Cube {
    XrPosef Pose;
    XrVector3f Scale;
};

struct IGraphicsPlugin {
    virtual ~IGraphicsPlugin() = default;

    virtual std::vector<std::string> GetInstanceExtensions() const = 0;

    virtual void InitializeDevice(XrInstance instance, XrSystemId systemId) = 0;

    virtual int64_t SelectColorSwapchainFormat(const std::vector<int64_t>& runtimeFormats) const = 0;

    virtual const XrBaseInStructure* GetGraphicsBinding() const = 0;

    virtual std::vector<XrSwapchainImageBaseHeader*> AllocateSwapchainImageStructs(
        uint32_t capacity, const XrSwapchainCreateInfo& swapchainCreateInfo) = 0;

    virtual void RenderView(const XrCompositionLayerProjectionView& layerView, const XrSwapchainImageBaseHeader* swapchainImage,
                            int64_t swapchainFormat, const std::vector<Cube>& cubes) = 0;

    virtual void RenderView(const XrCompositionLayerProjectionView& layerView, const XrSwapchainImageBaseHeader* swapchainImage,
                            int64_t swapchainFormat, const std::shared_ptr<MediaFrame>& frame, const int32_t eye) {};

    virtual void UploadStereoFrames(const std::shared_ptr<MediaFrame>& left,
                                    const std::shared_ptr<MediaFrame>& right) {}

    virtual bool CreateVideoSurfaces(int width, int height) { return false; }
    virtual void ReleaseVideoSurfaces() {}
    virtual ANativeWindow* GetVideoWindow(int eye) { return nullptr; }
    virtual void UpdateVideoTextures() {}
    virtual void EndVideoFrame() {}
    virtual VideoSurfaceSync* GetVideoSync() { return nullptr; }

    // Fisheye → equirect unwrap into an OpenXR swapchain image (compositor layer path).
    virtual void RenderVideoEquirectEye(int eye, const XrSwapchainImageBaseHeader* swapchainImage, int64_t swapchainFormat,
                                        int width, int height) {}
    // Copy the whole decoder frame once. Eyes crop SBS halves in the Equirect2 subImage.
    virtual void RenderVideoEquirectFrame(const XrSwapchainImageBaseHeader* swapchainImage, int64_t swapchainFormat,
                                          int width, int height) {
        RenderVideoEquirectEye(0, swapchainImage, swapchainFormat, width, height);
    }
    // Transparent eye buffer with HUD/rays only (drawn above video equirect layers).
    virtual void RenderHudOnly(const XrCompositionLayerProjectionView& layerView, const XrSwapchainImageBaseHeader* swapchainImage,
                               int64_t swapchainFormat, int eye) {}
    virtual bool WantsVideoEquirectLayer() const { return false; }
    virtual bool IsSwapEyes() { return false; }
    /** Decoder writes an Android surface the compositor samples. No GL video blit. */
    virtual void SetVideoPresentedByCompositor(bool on) { (void)on; }
    virtual bool IsVideoPresentedByCompositor() const { return false; }
    /** False when the latched video frame and color grade match the last equirect blit. */
    virtual bool VideoEquirectNeedsRedraw() const { return true; }
    virtual void MarkVideoEquirectRedrawn() {}

    virtual void SetVideoWidthHeight(int32_t videoWidth, int32_t videoHeight) {};

    /** After MediaExtractor reports coded size: fix 2D↔SBS (and TB-by-size) if probe was wrong. */
    virtual void ReclassifyVideoModeBySize(int width, int height) { (void)width; (void)height; }

    virtual void SetPlayer(CPlayer* player) {}
    virtual void SetPhotoMode(bool photo) { (void)photo; }

    virtual void SetColorKnobs(int mode, float exposure, float contrast, float gamma, float saturation,
                               bool limitedExpand) {}
    virtual void GetColorKnobs(int& mode, float& exposure, float& contrast, float& gamma, float& saturation,
                               bool& limitedExpand) const {}

    /**
     * Called once the runtime's color swapchain format is known (before any frame).
     * The grade that looks right depends on how the compositor decodes the buffer,
     * not on the product flavor: an sRGB swapchain is display-referred, a plain
     * RGBA8 one is treated as linear. Pick defaults from this, not from #ifdef.
     */
    virtual void ConfigureColorPipeline(int64_t colorSwapchainFormat, bool colorSpaceExtension) {
        (void)colorSwapchainFormat;
        (void)colorSpaceExtension;
    }

    // Head/view used for HUD hit-test (call once per frame before draw).
    virtual void UpdateHudInteraction(const XrPosef& viewPose, const XrFovf& fov,
                                      const XrPosef* aimPose, const bool* aimValid, int aimCount) {}

    // HUD prev/next asked to leave VR and open adjacent video (consume once).
    virtual bool ConsumeExitPlaybackRequest() { return false; }

    struct controllerInputAction {
        float x = 0.f;
        float y = 0.f;
        int hand = 0;
        bool aPressed = false;
        bool bPressed = false;
        bool xPressed = false;
        bool yPressed = false;
        bool triggerPressed = false;
        bool stickPressed = false;
        float triggerValue = 0.f;
    };
    virtual void SetInputAction(int hand /*0-left, 1-right*/, controllerInputAction &input) {};

    virtual uint32_t GetSupportedSwapchainSampleCount(const XrViewConfigurationView& view) {
        return view.recommendedSwapchainSampleCount;
    }
};

std::shared_ptr<IGraphicsPlugin> CreateGraphicsPlugin(const std::shared_ptr<struct Options>& options,
                                                      std::shared_ptr<struct IPlatformPlugin> platformPlugin);
