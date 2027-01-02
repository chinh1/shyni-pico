#define XR_USE_PLATFORM_ANDROID
#define XR_USE_GRAPHICS_API_OPENGL_ES

#include <jni.h>
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <android/log.h>
#include <android/bitmap.h>
#include <openxr/openxr.h>
#include <openxr/openxr_platform.h>

#include <atomic>
#include <chrono>
#include <cmath>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "vr_math.h"
#include "vr_shaders.h"
#include "vr_geometry.h"

#define LOG_TAG "ShyniVR-XR"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#ifndef GL_SRGB8_ALPHA8
#define GL_SRGB8_ALPHA8 0x8C43
#endif
#ifndef GL_RGBA8
#define GL_RGBA8 0x8058
#endif

namespace {

enum ProjectionMode : int {
    PROJ_FLAT = 0,
    PROJ_CURVED = 1,
    PROJ_VR180 = 2,
    PROJ_VR360 = 3,
    PROJ_FISHEYE = 4
};

struct VrConfig {
    int projection = PROJ_CURVED;
    int stereo = 0; // 0=MONO, 1=SBS, 2=OU, 3=SBS_SWAP, 4=OU_SWAP
    float distance = 3.0f;
    float scale = 1.25f;
    float heightOffset = 0.0f;
    float curvature = 0.38f;
    float cinemaDim = 0.65f;
    float sharpness = 0.35f;
    float subtitleMargin = 0.12f; // 0..0.6, fraction of screen height above the bottom edge
    float tiltDeg = 0.0f;         // screen pitch in degrees (negative = tilt down towards viewer)
    float saturation = 1.0f;      // 0 (grayscale) .. 1.5
    float colorTemp = 0.0f;       // -1 (cool) .. 0 (neutral) .. +1 (warm)
    float videoAspect = 16.0f / 9.0f;
    float videoTexW = 1920.0f;
    float videoTexH = 1080.0f;
    bool panelVisible = true;
    bool passthrough = false;
    bool lockToHead = false;
    bool dirtyMesh = true;
};

struct PixelBuffer {
    int width = 0;
    int height = 0;
    std::vector<uint8_t> rgba;
    bool dirty = false;
};

struct SwapchainCtx {
    XrSwapchain handle = XR_NULL_HANDLE;
    int32_t width = 0;
    int32_t height = 0;
    std::vector<XrSwapchainImageOpenGLESKHR> images;
    std::vector<GLuint> fbos;
    std::vector<GLuint> depthRbos;
};

static GLuint compileShader(GLenum type, const char* src) {
    GLuint sh = glCreateShader(type);
    glShaderSource(sh, 1, &src, nullptr);
    glCompileShader(sh);
    GLint ok = 0;
    glGetShaderiv(sh, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[1024];
        glGetShaderInfoLog(sh, sizeof(log), nullptr, log);
        LOGE("Shader compile error: %s", log);
        glDeleteShader(sh);
        return 0;
    }
    return sh;
}

static GLuint linkProgram(const char* vsSrc, const char* fsSrc) {
    GLuint vs = compileShader(GL_VERTEX_SHADER, vsSrc);
    GLuint fs = compileShader(GL_FRAGMENT_SHADER, fsSrc);
    if (!vs || !fs) {
        if (vs) glDeleteShader(vs);
        if (fs) glDeleteShader(fs);
        return 0;
    }
    GLuint prog = glCreateProgram();
    glAttachShader(prog, vs);
    glAttachShader(prog, fs);
    glLinkProgram(prog);
    GLint ok = 0;
    glGetProgramiv(prog, GL_LINK_STATUS, &ok);
    glDeleteShader(vs);
    glDeleteShader(fs);
    if (!ok) {
        char log[1024];
        glGetProgramInfoLog(prog, sizeof(log), nullptr, log);
        LOGE("Program link error: %s", log);
        glDeleteProgram(prog);
        return 0;
    }
    return prog;
}

class XrPlayerEngine {
public:
    JavaVM* vm = nullptr;
    jobject bridgeObj = nullptr;
    jobject activityObj = nullptr;

    jmethodID midCreateVideoSurface = nullptr;
    jmethodID midUpdateVideoFrame = nullptr;
    jmethodID midPanelPointer = nullptr;
    jmethodID midControllerAction = nullptr;
    jmethodID midXrInitFailed = nullptr;
    jmethodID midXrSessionActive = nullptr;

    std::atomic<bool> running{false};
    std::atomic<bool> paused{false};
    std::atomic<bool> recenterRequested{true};
    std::thread renderThread;

    std::mutex cfgMutex;
    VrConfig cfg;

    std::mutex panelMutex;
    PixelBuffer panelBuf;

    std::mutex subMutex;
    PixelBuffer subBuf;
    std::atomic<bool> hasSubTexture{false};

    std::mutex texMatMutex;
    float videoTexMatrix[16] = {
        1, 0, 0, 0,
        0, 1, 0, 0,
        0, 0, 1, 0,
        0, 0, 0, 1
    };

    // EGL
    EGLDisplay eglDisplay = EGL_NO_DISPLAY;
    EGLContext eglContext = EGL_NO_CONTEXT;
    EGLSurface eglSurface = EGL_NO_SURFACE;
    EGLConfig eglConfig = nullptr;

    // OpenXR
    XrInstance xrInstance = XR_NULL_HANDLE;
    XrSystemId xrSystemId = XR_NULL_SYSTEM_ID;
    XrSession xrSession = XR_NULL_HANDLE;
    XrSpace appSpace = XR_NULL_HANDLE;
    XrSessionState sessionState = XR_SESSION_STATE_UNKNOWN;
    bool sessionRunning = false;
    bool supportsAlphaBlend = false;

    std::vector<XrViewConfigurationView> configViews;
    std::vector<SwapchainCtx> swapchains;
    std::vector<XrView> views;

    // Input actions
    XrActionSet actionSet = XR_NULL_HANDLE;
    XrAction aimAction = XR_NULL_HANDLE;
    XrAction triggerClickAction = XR_NULL_HANDLE;
    // Two FLOAT actions instead of one VECTOR2F "/input/thumbstick" action: the PICO Ultra
    // profile only declares /input/thumbstick/x and /input/thumbstick/y, and one invalid
    // suggested binding makes the runtime drop the whole interaction profile.
    XrAction thumbXAction = XR_NULL_HANDLE;
    XrAction thumbYAction = XR_NULL_HANDLE;
    XrAction hapticAction = XR_NULL_HANDLE;
    XrAction playPauseAction = XR_NULL_HANDLE;
    XrAction menuAction = XR_NULL_HANDLE;
    XrAction backAction = XR_NULL_HANDLE;
    XrAction gripAction = XR_NULL_HANDLE;
    XrPath handPaths[2] = {XR_NULL_PATH, XR_NULL_PATH};
    XrSpace handSpaces[2] = {XR_NULL_HANDLE, XR_NULL_HANDLE};
    uint64_t lastLoggedProfile[2] = {0, 0};

    bool prevTrigger[2] = {false, false};
    bool prevPlayBtn = false;
    bool prevMenuBtn = false;
    bool prevBackBtn = false;
    bool prevGripBtn = false;
    float seekCooldown = 0.0f;
    float recenterYaw = 0.0f;

    // GL resources
    GLuint videoProg = 0, panelProg = 0, colorProg = 0, floorProg = 0, backdropProg = 0;
    GLint uVideoMvp = -1, uVideoTexMatrix = -1, uVideoTex = -1, uVideoEye = -1, uVideoStereo = -1, uVideoTexel = -1, uVideoSharp = -1;
    GLint uVideoProj = -1, uVideoFishFov = -1, uVideoSat = -1, uVideoGain = -1;
    GLint uPanelMvp = -1, uPanelTex = -1, uPanelAlpha = -1;
    GLint uColorMvp = -1, uColorVal = -1;
    GLint uFloorMvp = -1, uFloorDim = -1;
    GLint uBackdropMvp = -1, uBackdropDim = -1;

    GLuint videoTex = 0;
    GLuint panelTex = 0;
    GLuint subTex = 0;
    int panelAllocW = 0, panelAllocH = 0;
    int subAllocW = 0, subAllocH = 0;
    GLuint rayVao = 0, rayVbo = 0;

    Mesh screenMesh;
    Mesh bezelMesh;
    Mesh panelMesh;
    Mesh subMesh;
    Mesh floorMesh;
    Mesh domeMesh;

    int lastScreenProj = -1;
    float lastScreenAspect = -1.0f;
    float lastScreenCurve = -1.0f;
    float lastScreenScale = -1.0f;

    bool start(JNIEnv* env, jobject activity, jobject bridge) {
        env->GetJavaVM(&vm);
        activityObj = env->NewGlobalRef(activity);
        bridgeObj = env->NewGlobalRef(bridge);

        jclass cls = env->GetObjectClass(bridge);
        midCreateVideoSurface = env->GetMethodID(cls, "onCreateVideoSurface", "(I)V");
        midUpdateVideoFrame = env->GetMethodID(cls, "onUpdateVideoFrame", "()V");
        midPanelPointer = env->GetMethodID(cls, "onPanelPointer", "(FFZZZ)V");
        midControllerAction = env->GetMethodID(cls, "onControllerAction", "(I)V");
        midXrInitFailed = env->GetMethodID(cls, "onXrInitFailed", "(Ljava/lang/String;)V");
        midXrSessionActive = env->GetMethodID(cls, "onXrSessionActive", "(Z)V");

        running.store(true);
        renderThread = std::thread([this]() { threadMain(); });
        return true;
    }

    void stop(JNIEnv* env) {
        running.store(false);
        if (renderThread.joinable()) {
            renderThread.join();
        }
        if (bridgeObj) {
            env->DeleteGlobalRef(bridgeObj);
            bridgeObj = nullptr;
        }
        if (activityObj) {
            env->DeleteGlobalRef(activityObj);
            activityObj = nullptr;
        }
    }

private:
    void notifyFailed(JNIEnv* env, const char* msg) {
        LOGE("OpenXR failure: %s", msg);
        if (env && bridgeObj && midXrInitFailed) {
            jstring s = env->NewStringUTF(msg);
            env->CallVoidMethod(bridgeObj, midXrInitFailed, s);
            env->DeleteLocalRef(s);
        }
    }

    bool initEgl() {
        eglDisplay = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL_NO_DISPLAY) return false;
        EGLint maj = 0, min = 0;
        if (!eglInitialize(eglDisplay, &maj, &min)) return false;

        const EGLint cfgAttribs[] = {
            EGL_RED_SIZE, 8,
            EGL_GREEN_SIZE, 8,
            EGL_BLUE_SIZE, 8,
            EGL_ALPHA_SIZE, 8,
            EGL_DEPTH_SIZE, 24,
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
            EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
            EGL_NONE
        };
        EGLint numCfg = 0;
        if (!eglChooseConfig(eglDisplay, cfgAttribs, &eglConfig, 1, &numCfg) || numCfg == 0) {
            return false;
        }

        const EGLint ctxAttribs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
        eglContext = eglCreateContext(eglDisplay, eglConfig, EGL_NO_CONTEXT, ctxAttribs);
        if (eglContext == EGL_NO_CONTEXT) return false;

        const EGLint surfAttribs[] = {EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE};
        eglSurface = eglCreatePbufferSurface(eglDisplay, eglConfig, surfAttribs);
        if (eglSurface == EGL_NO_SURFACE) return false;

        return eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext) == EGL_TRUE;
    }

    bool initOpenXr(JNIEnv* env) {
        // Initialize Khronos Android loader
        PFN_xrInitializeLoaderKHR pfnInitLoader = nullptr;
        XrResult res = xrGetInstanceProcAddr(
            XR_NULL_HANDLE, "xrInitializeLoaderKHR",
            reinterpret_cast<PFN_xrVoidFunction*>(&pfnInitLoader)
        );
        if (XR_FAILED(res) || !pfnInitLoader) {
            notifyFailed(env, "이 기기에서 OpenXR 로더를 초기화할 수 없습니다.");
            return false;
        }
        XrLoaderInitInfoAndroidKHR loaderInit{};
        loaderInit.type = XR_TYPE_LOADER_INIT_INFO_ANDROID_KHR;
        loaderInit.applicationVM = vm;
        loaderInit.applicationContext = activityObj;
        res = pfnInitLoader(reinterpret_cast<const XrLoaderInitInfoBaseHeaderKHR*>(&loaderInit));
        if (XR_FAILED(res)) {
            notifyFailed(env, "OpenXR Android 런타임 연결에 실패했습니다.");
            return false;
        }

        // Check supported extensions
        uint32_t extCount = 0;
        xrEnumerateInstanceExtensionProperties(nullptr, 0, &extCount, nullptr);
        std::vector<XrExtensionProperties> exts(extCount, {XR_TYPE_EXTENSION_PROPERTIES});
        xrEnumerateInstanceExtensionProperties(nullptr, extCount, &extCount, exts.data());

        bool hasGles = false, hasAndroidCreate = false;
        bool hasBdController = false, hasBdUltraController = false;
        for (const auto& e : exts) {
            if (strcmp(e.extensionName, XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME) == 0) hasGles = true;
            if (strcmp(e.extensionName, XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME) == 0) hasAndroidCreate = true;
            if (strcmp(e.extensionName, XR_BD_CONTROLLER_INTERACTION_EXTENSION_NAME) == 0) hasBdController = true;
            if (strcmp(e.extensionName, "XR_BD_ultra_controller_interaction") == 0) hasBdUltraController = true;
        }
        if (!hasGles) {
            notifyFailed(env, "OpenXR OpenGL ES 확장을 지원하지 않는 런타임입니다.");
            return false;
        }

        std::vector<const char*> enabledExts = {XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME};
        if (hasAndroidCreate) enabledExts.push_back(XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME);
        // PICO controller interaction profiles (pico4 / pico neo3 / pico ultra) are only
        // recognized by the runtime when their vendor extension is enabled on the instance.
        // Without this, only khr/simple_controller binds (aim + trigger), so the thumbstick,
        // A/B/X/Y and squeeze buttons silently do nothing.
        if (hasBdController) enabledExts.push_back(XR_BD_CONTROLLER_INTERACTION_EXTENSION_NAME);
        if (hasBdUltraController) enabledExts.push_back("XR_BD_ultra_controller_interaction");
        LOGI("XR extensions: bdController=%s bdUltraController=%s",
             hasBdController ? "yes" : "no", hasBdUltraController ? "yes" : "no");

        XrInstanceCreateInfoAndroidKHR androidCreateInfo{};
        androidCreateInfo.type = XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR;
        androidCreateInfo.applicationVM = vm;
        androidCreateInfo.applicationActivity = activityObj;

        XrInstanceCreateInfo createInfo{};
        createInfo.type = XR_TYPE_INSTANCE_CREATE_INFO;
        createInfo.next = hasAndroidCreate ? &androidCreateInfo : nullptr;
        strncpy(createInfo.applicationInfo.applicationName, "Shyni VR", XR_MAX_APPLICATION_NAME_SIZE - 1);
        createInfo.applicationInfo.applicationVersion = 1;
        strncpy(createInfo.applicationInfo.engineName, "ShyniVR-OpenXR", XR_MAX_ENGINE_NAME_SIZE - 1);
        createInfo.applicationInfo.engineVersion = 1;
        createInfo.applicationInfo.apiVersion = XR_MAKE_VERSION(1, 0, 0);
        createInfo.enabledExtensionCount = static_cast<uint32_t>(enabledExts.size());
        createInfo.enabledExtensionNames = enabledExts.data();

        res = xrCreateInstance(&createInfo, &xrInstance);
        if (XR_FAILED(res)) {
            notifyFailed(env, "OpenXR 인스턴스 생성 실패 (PICO OS VR 런타임 확인 필요)");
            return false;
        }

        XrSystemGetInfo sysInfo{};
        sysInfo.type = XR_TYPE_SYSTEM_GET_INFO;
        sysInfo.formFactor = XR_FORM_FACTOR_HEAD_MOUNTED_DISPLAY;
        res = xrGetSystem(xrInstance, &sysInfo, &xrSystemId);
        if (XR_FAILED(res)) {
            notifyFailed(env, "VR 헤드셋 시스템을 찾지 못했습니다.");
            return false;
        }

        // Check whether the runtime can composite our layers over passthrough (alpha blend).
        uint32_t blendCount = 0;
        if (XR_SUCCEEDED(xrEnumerateEnvironmentBlendModes(
                xrInstance, xrSystemId, XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO,
                0, &blendCount, nullptr)) && blendCount > 0) {
            std::vector<XrEnvironmentBlendMode> blends(blendCount);
            if (XR_SUCCEEDED(xrEnumerateEnvironmentBlendModes(
                    xrInstance, xrSystemId, XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO,
                    blendCount, &blendCount, blends.data()))) {
                for (auto b : blends) {
                    if (b == XR_ENVIRONMENT_BLEND_MODE_ALPHA_BLEND) supportsAlphaBlend = true;
                }
            }
        }
        LOGI("XR environment blend modes: alphaBlend=%s", supportsAlphaBlend ? "yes" : "no");

        // Must query GLES graphics requirements before xrCreateSession
        PFN_xrGetOpenGLESGraphicsRequirementsKHR pfnGetGlesReq = nullptr;
        xrGetInstanceProcAddr(xrInstance, "xrGetOpenGLESGraphicsRequirementsKHR",
                              reinterpret_cast<PFN_xrVoidFunction*>(&pfnGetGlesReq));
        if (pfnGetGlesReq) {
            XrGraphicsRequirementsOpenGLESKHR req{};
            req.type = XR_TYPE_GRAPHICS_REQUIREMENTS_OPENGL_ES_KHR;
            pfnGetGlesReq(xrInstance, xrSystemId, &req);
        }

        XrGraphicsBindingOpenGLESAndroidKHR binding{};
        binding.type = XR_TYPE_GRAPHICS_BINDING_OPENGL_ES_ANDROID_KHR;
        binding.display = eglDisplay;
        binding.config = eglConfig;
        binding.context = eglContext;

        XrSessionCreateInfo sessInfo{};
        sessInfo.type = XR_TYPE_SESSION_CREATE_INFO;
        sessInfo.next = &binding;
        sessInfo.systemId = xrSystemId;
        res = xrCreateSession(xrInstance, &sessInfo, &xrSession);
        if (XR_FAILED(res)) {
            notifyFailed(env, "OpenXR 세션 생성에 실패했습니다.");
            return false;
        }

        // Reference space (LOCAL preferred for seated cinema viewing)
        XrReferenceSpaceCreateInfo spaceInfo{};
        spaceInfo.type = XR_TYPE_REFERENCE_SPACE_CREATE_INFO;
        spaceInfo.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_LOCAL;
        spaceInfo.poseInReferenceSpace.orientation = {0, 0, 0, 1};
        spaceInfo.poseInReferenceSpace.position = {0, 0, 0};
        if (XR_FAILED(xrCreateReferenceSpace(xrSession, &spaceInfo, &appSpace))) {
            spaceInfo.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_VIEW;
            xrCreateReferenceSpace(xrSession, &spaceInfo, &appSpace);
        }

        // Stereo views & swapchains
        uint32_t viewCount = 0;
        xrEnumerateViewConfigurationViews(xrInstance, xrSystemId, XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO, 0, &viewCount, nullptr);
        configViews.resize(viewCount, {XR_TYPE_VIEW_CONFIGURATION_VIEW});
        xrEnumerateViewConfigurationViews(xrInstance, xrSystemId, XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO, viewCount, &viewCount, configViews.data());
        views.resize(viewCount, {XR_TYPE_VIEW});

        uint32_t fmtCount = 0;
        xrEnumerateSwapchainFormats(xrSession, 0, &fmtCount, nullptr);
        std::vector<int64_t> formats(fmtCount);
        xrEnumerateSwapchainFormats(xrSession, fmtCount, &fmtCount, formats.data());
        // Prefer linear GL_RGBA8 so video doesn't get double-gamma washed out on PICO 4!
        int64_t chosenFmt = formats.empty() ? GL_RGBA8 : formats[0];
        for (int64_t f : formats) {
            if (f == GL_RGBA8) { chosenFmt = f; break; }
        }

        swapchains.resize(viewCount);
        for (uint32_t i = 0; i < viewCount; ++i) {
            auto& sc = swapchains[i];
            // 1.25x supersampling for noticeably sharper video & VR panel text!
            int32_t reqW = static_cast<int32_t>(configViews[i].recommendedImageRectWidth * 1.25f);
            int32_t reqH = static_cast<int32_t>(configViews[i].recommendedImageRectHeight * 1.25f);
            int32_t maxW = static_cast<int32_t>(configViews[i].maxImageRectWidth);
            int32_t maxH = static_cast<int32_t>(configViews[i].maxImageRectHeight);
            sc.width = std::min(reqW, maxW > 0 ? maxW : reqW);
            sc.height = std::min(reqH, maxH > 0 ? maxH : reqH);
            XrSwapchainCreateInfo sci{};
            sci.type = XR_TYPE_SWAPCHAIN_CREATE_INFO;
            sci.usageFlags = XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT | XR_SWAPCHAIN_USAGE_SAMPLED_BIT;
            sci.format = chosenFmt;
            sci.sampleCount = 1;
            sci.width = sc.width;
            sci.height = sc.height;
            sci.faceCount = 1;
            sci.arraySize = 1;
            sci.mipCount = 1;
            if (XR_FAILED(xrCreateSwapchain(xrSession, &sci, &sc.handle))) {
                notifyFailed(env, "OpenXR 스왑체인 생성 실패");
                return false;
            }
            uint32_t imgCount = 0;
            xrEnumerateSwapchainImages(sc.handle, 0, &imgCount, nullptr);
            sc.images.resize(imgCount, {XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR});
            xrEnumerateSwapchainImages(sc.handle, imgCount, &imgCount, reinterpret_cast<XrSwapchainImageBaseHeader*>(sc.images.data()));

            sc.fbos.resize(imgCount);
            sc.depthRbos.resize(imgCount);
            glGenFramebuffers(imgCount, sc.fbos.data());
            glGenRenderbuffers(imgCount, sc.depthRbos.data());
            for (uint32_t j = 0; j < imgCount; ++j) {
                glBindRenderbuffer(GL_RENDERBUFFER, sc.depthRbos[j]);
                glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH_COMPONENT24, sc.width, sc.height);
                glBindFramebuffer(GL_FRAMEBUFFER, sc.fbos[j]);
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, sc.images[j].image, 0);
                glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, sc.depthRbos[j]);
            }
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
        }

        initActions();
        LOGI("OpenXR initialized: %u views (%dx%d)", viewCount, swapchains[0].width, swapchains[0].height);
        return true;
    }

    XrPath strToPath(const char* s) {
        XrPath p = XR_NULL_PATH;
        xrStringToPath(xrInstance, s, &p);
        return p;
    }

    void trySuggestProfile(const char* profilePath, const std::vector<XrActionSuggestedBinding>& bindings) {
        XrInteractionProfileSuggestedBinding sug{};
        sug.type = XR_TYPE_INTERACTION_PROFILE_SUGGESTED_BINDING;
        sug.interactionProfile = strToPath(profilePath);
        sug.countSuggestedBindings = static_cast<uint32_t>(bindings.size());
        sug.suggestedBindings = bindings.data();
        XrResult r = xrSuggestInteractionProfileBindings(xrInstance, &sug);
        if (XR_FAILED(r)) {
            LOGW("Interaction profile skipped: %s (res=%d)", profilePath, r);
        } else {
            LOGI("Interaction profile suggested: %s (%zu bindings)", profilePath, bindings.size());
        }
    }

    void pulseHaptic(int hand, float amplitude) {
        if (hapticAction == XR_NULL_HANDLE || sessionState != XR_SESSION_STATE_FOCUSED) return;
        if (hand < 0 || hand > 1) return;
        XrHapticActionInfo hai{XR_TYPE_HAPTIC_ACTION_INFO};
        hai.action = hapticAction;
        hai.subactionPath = handPaths[hand];
        XrHapticVibration vib{XR_TYPE_HAPTIC_VIBRATION};
        vib.duration = XR_MIN_HAPTIC_DURATION;
        vib.frequency = XR_FREQUENCY_UNSPECIFIED;
        vib.amplitude = amplitude;
        xrApplyHapticFeedback(xrSession, &hai, reinterpret_cast<const XrHapticBaseHeader*>(&vib));
    }

    void initActions() {
        XrActionSetCreateInfo asci{};
        asci.type = XR_TYPE_ACTION_SET_CREATE_INFO;
        strcpy(asci.actionSetName, "shynivr_controls");
        strcpy(asci.localizedActionSetName, "Shyni VR Controls");
        asci.priority = 0;
        if (XR_FAILED(xrCreateActionSet(xrInstance, &asci, &actionSet))) {
            LOGW("xrCreateActionSet failed");
            actionSet = XR_NULL_HANDLE;
            return;
        }

        handPaths[0] = strToPath("/user/hand/left");
        handPaths[1] = strToPath("/user/hand/right");

        auto makeAction = [&](const char* name, const char* loc, XrActionType type, bool subaction) {
            XrActionCreateInfo aci{};
            aci.type = XR_TYPE_ACTION_CREATE_INFO;
            aci.actionType = type;
            strcpy(aci.actionName, name);
            strcpy(aci.localizedActionName, loc);
            if (subaction) {
                aci.countSubactionPaths = 2;
                aci.subactionPaths = handPaths;
            }
            XrAction a = XR_NULL_HANDLE;
            xrCreateAction(actionSet, &aci, &a);
            return a;
        };

        aimAction = makeAction("aim_pose", "Aim Pose", XR_ACTION_TYPE_POSE_INPUT, true);
        triggerClickAction = makeAction("trigger_click", "Trigger Click", XR_ACTION_TYPE_BOOLEAN_INPUT, true);
        thumbXAction = makeAction("thumb_x", "Thumbstick X", XR_ACTION_TYPE_FLOAT_INPUT, true);
        thumbYAction = makeAction("thumb_y", "Thumbstick Y", XR_ACTION_TYPE_FLOAT_INPUT, true);
        hapticAction = makeAction("haptic", "Haptic", XR_ACTION_TYPE_VIBRATION_OUTPUT, true);
        playPauseAction = makeAction("play_pause", "Play Pause", XR_ACTION_TYPE_BOOLEAN_INPUT, false);
        menuAction = makeAction("toggle_menu", "Toggle Menu", XR_ACTION_TYPE_BOOLEAN_INPUT, false);
        backAction = makeAction("back", "Back", XR_ACTION_TYPE_BOOLEAN_INPUT, false);
        gripAction = makeAction("recenter", "Recenter", XR_ACTION_TYPE_BOOLEAN_INPUT, false);

        // Bindings shared by the two-hand controller profiles with face buttons + squeeze:
        // PICO 4, PICO Neo3, PICO Ultra (bd) and Oculus Touch.
        // IMPORTANT: xrSuggestInteractionProfileBindings rejects the WHOLE profile when a
        // single path is not part of it, so only paths that exist in every listed profile
        // are used here. Thumbstick is bound per axis (/x, /y as FLOAT) because the PICO
        // Ultra profile does not declare the combined "/input/thumbstick" path.
        std::vector<XrActionSuggestedBinding> full = {
            {aimAction, strToPath("/user/hand/left/input/aim/pose")},
            {aimAction, strToPath("/user/hand/right/input/aim/pose")},
            {triggerClickAction, strToPath("/user/hand/left/input/trigger/click")},
            {triggerClickAction, strToPath("/user/hand/right/input/trigger/click")},
            {thumbXAction, strToPath("/user/hand/left/input/thumbstick/x")},
            {thumbXAction, strToPath("/user/hand/right/input/thumbstick/x")},
            {thumbYAction, strToPath("/user/hand/left/input/thumbstick/y")},
            {thumbYAction, strToPath("/user/hand/right/input/thumbstick/y")},
            {hapticAction, strToPath("/user/hand/left/output/haptic")},
            {hapticAction, strToPath("/user/hand/right/output/haptic")},
            {playPauseAction, strToPath("/user/hand/right/input/a/click")},
            {playPauseAction, strToPath("/user/hand/left/input/x/click")},
            // Left Y = panel toggle, Right B = back/exit the VR player (closes everything).
            {menuAction, strToPath("/user/hand/left/input/y/click")},
            {backAction, strToPath("/user/hand/right/input/b/click")},
            {gripAction, strToPath("/user/hand/right/input/squeeze/click")},
            {gripAction, strToPath("/user/hand/left/input/squeeze/click")},
            {gripAction, strToPath("/user/hand/right/input/thumbstick/click")},
        };
        const char* fullProfiles[] = {
            "/interaction_profiles/bytedance/pico_ultra_controller_bd",
            "/interaction_profiles/bytedance/pico_ultra_controller",
            "/interaction_profiles/bytedance/pico4_controller",
            "/interaction_profiles/bytedance/pico4_controller_bd",
            "/interaction_profiles/bytedance/pico_neo3_controller",
            "/interaction_profiles/bytedance/pico_neo3_controller_bd",
            "/interaction_profiles/oculus/touch_controller",
        };
        for (const char* profile : fullProfiles) trySuggestProfile(profile, full);

        // PICO G3: single controller without face buttons or squeeze.
        std::vector<XrActionSuggestedBinding> g3 = {
            {aimAction, strToPath("/user/hand/left/input/aim/pose")},
            {aimAction, strToPath("/user/hand/right/input/aim/pose")},
            {triggerClickAction, strToPath("/user/hand/left/input/trigger/click")},
            {triggerClickAction, strToPath("/user/hand/right/input/trigger/click")},
            {thumbXAction, strToPath("/user/hand/left/input/thumbstick/x")},
            {thumbYAction, strToPath("/user/hand/left/input/thumbstick/y")},
        };
        trySuggestProfile("/interaction_profiles/bytedance/pico_g3_controller", g3);
        trySuggestProfile("/interaction_profiles/bytedance/pico_g3_controller_bd", g3);

        // Khronos simple controller fallback (aim + select/trigger only).
        std::vector<XrActionSuggestedBinding> simple = {
            {aimAction, strToPath("/user/hand/left/input/aim/pose")},
            {aimAction, strToPath("/user/hand/right/input/aim/pose")},
            {triggerClickAction, strToPath("/user/hand/left/input/select/click")},
            {triggerClickAction, strToPath("/user/hand/right/input/select/click")},
        };
        trySuggestProfile("/interaction_profiles/khr/simple_controller", simple);

        XrSessionActionSetsAttachInfo attach{};
        attach.type = XR_TYPE_SESSION_ACTION_SETS_ATTACH_INFO;
        attach.countActionSets = 1;
        attach.actionSets = &actionSet;
        XrResult ar = xrAttachSessionActionSets(xrSession, &attach);
        if (XR_FAILED(ar)) LOGW("xrAttachSessionActionSets failed: %d", ar);

        for (int i = 0; i < 2; ++i) {
            XrActionSpaceCreateInfo sp{};
            sp.type = XR_TYPE_ACTION_SPACE_CREATE_INFO;
            sp.action = aimAction;
            sp.subactionPath = handPaths[i];
            sp.poseInActionSpace.orientation = {0, 0, 0, 1};
            sp.poseInActionSpace.position = {0, 0, 0};
            xrCreateActionSpace(xrSession, &sp, &handSpaces[i]);
        }
    }

    void logInteractionProfiles() {
        for (int h = 0; h < 2; ++h) {
            XrInteractionProfileState ips{XR_TYPE_INTERACTION_PROFILE_STATE};
            if (XR_FAILED(xrGetCurrentInteractionProfile(xrSession, handPaths[h], &ips))) continue;
            if (ips.interactionProfile == lastLoggedProfile[h]) continue;
            lastLoggedProfile[h] = ips.interactionProfile;
            if (ips.interactionProfile == XR_NULL_PATH) {
                LOGI("Active interaction profile hand %d: (none / controller asleep)", h);
            } else {
                char buf[XR_MAX_PATH_LENGTH] = {0};
                uint32_t len = 0;
                if (XR_SUCCEEDED(xrPathToString(xrInstance, ips.interactionProfile, sizeof(buf), &len, buf))) {
                    LOGI("Active interaction profile hand %d: %s", h, buf);
                }
            }
        }
    }

    void initGlResources(JNIEnv* env) {
        videoProg = linkProgram(kVideoVertexShader, kVideoFragmentShader);
        uVideoMvp = glGetUniformLocation(videoProg, "uMvp");
        uVideoTexMatrix = glGetUniformLocation(videoProg, "uTexMatrix");
        uVideoTex = glGetUniformLocation(videoProg, "uTex");
        uVideoEye = glGetUniformLocation(videoProg, "uEye");
        uVideoStereo = glGetUniformLocation(videoProg, "uStereoMode");
        uVideoTexel = glGetUniformLocation(videoProg, "uTexelSize");
        uVideoSharp = glGetUniformLocation(videoProg, "uSharpness");
        uVideoProj = glGetUniformLocation(videoProg, "uProjection");
        uVideoFishFov = glGetUniformLocation(videoProg, "uFisheyeFov");
        uVideoSat = glGetUniformLocation(videoProg, "uSaturation");
        uVideoGain = glGetUniformLocation(videoProg, "uColorGain");

        panelProg = linkProgram(kPanelVertexShader, kPanelFragmentShader);
        uPanelMvp = glGetUniformLocation(panelProg, "uMvp");
        uPanelTex = glGetUniformLocation(panelProg, "uTex");
        uPanelAlpha = glGetUniformLocation(panelProg, "uAlpha");

        colorProg = linkProgram(kColorVertexShader, kColorFragmentShader);
        uColorMvp = glGetUniformLocation(colorProg, "uMvp");
        uColorVal = glGetUniformLocation(colorProg, "uColor");

        floorProg = linkProgram(kFloorVertexShader, kFloorFragmentShader);
        uFloorMvp = glGetUniformLocation(floorProg, "uMvp");
        uFloorDim = glGetUniformLocation(floorProg, "uDim");

        backdropProg = linkProgram(kBackdropVertexShader, kBackdropFragmentShader);
        uBackdropMvp = glGetUniformLocation(backdropProg, "uMvp");
        uBackdropDim = glGetUniformLocation(backdropProg, "uDim");

        // External video texture for Media3 SurfaceTexture
        glGenTextures(1, &videoTex);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, videoTex);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);

        glGenTextures(1, &panelTex);
        glBindTexture(GL_TEXTURE_2D, panelTex);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);

        glGenTextures(1, &subTex);
        glBindTexture(GL_TEXTURE_2D, subTex);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);

        // Laser ray line VAO
        glGenVertexArrays(1, &rayVao);
        glGenBuffers(1, &rayVbo);
        glBindVertexArray(rayVao);
        glBindBuffer(GL_ARRAY_BUFFER, rayVbo);
        float zeroRay[6] = {0, 0, 0, 0, 0, -1};
        glBufferData(GL_ARRAY_BUFFER, sizeof(zeroRay), zeroRay, GL_DYNAMIC_DRAW);
        glEnableVertexAttribArray(0);
        glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, 3 * sizeof(float), (void*)0);
        glBindVertexArray(0);

        buildFlatQuad(panelMesh, 2.05f, 0.96f, true);
        buildFlatQuad(subMesh, 2.4f, 0.36f, true);
        buildFloorPlane(floorMesh, 20.0f, -1.45f);
        buildSphereMesh(domeMesh, 32.0f, 360.0f, 36, 24);

        // Hand video OES texture ID to Kotlin to create SurfaceTexture + Surface for Media3
        env->CallVoidMethod(bridgeObj, midCreateVideoSurface, static_cast<jint>(videoTex));
    }

    void updateScreenMesh(const VrConfig& c) {
        bool need = c.dirtyMesh ||
                    lastScreenProj != c.projection ||
                    std::fabs(lastScreenAspect - c.videoAspect) > 0.01f ||
                    std::fabs(lastScreenCurve - c.curvature) > 0.01f ||
                    std::fabs(lastScreenScale - c.scale) > 0.01f;
        if (!need) return;

        float aspect = c.videoAspect;
        if (aspect < 0.4f || aspect > 4.5f) aspect = 16.0f / 9.0f;
        float w = 3.4f * c.scale;
        float h = w / aspect;

        if (c.projection == PROJ_FLAT) {
            buildFlatQuad(screenMesh, w, h, false);
            buildFlatQuad(bezelMesh, w + 0.08f, h + 0.08f, false);
        } else if (c.projection == PROJ_CURVED) {
            buildCurvedScreen(screenMesh, w, h, c.curvature, false);
            buildCurvedScreen(bezelMesh, w + 0.08f, h + 0.08f, c.curvature, false);
        } else if (c.projection == PROJ_VR180 || c.projection == PROJ_FISHEYE) {
            float rad = 8.0f / std::max(0.5f, c.scale * 0.75f);
            buildSphereMesh(screenMesh, rad, 180.0f, 64, 48);
        } else {
            float rad = 8.0f / std::max(0.5f, c.scale * 0.75f);
            buildSphereMesh(screenMesh, rad, 360.0f, 72, 48);
        }
        lastScreenProj = c.projection;
        lastScreenAspect = c.videoAspect;
        lastScreenCurve = c.curvature;
        lastScreenScale = c.scale;
    }

    void uploadTextureIfDirty(GLuint tex, std::mutex& mtx, PixelBuffer& buf, int& allocW, int& allocH) {
        std::lock_guard<std::mutex> lock(mtx);
        if (!buf.dirty || buf.width <= 0 || buf.height <= 0 || buf.rgba.empty()) return;
        glBindTexture(GL_TEXTURE_2D, tex);
        if (buf.width != allocW || buf.height != allocH) {
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, buf.width, buf.height, 0, GL_RGBA, GL_UNSIGNED_BYTE, buf.rgba.data());
            allocW = buf.width;
            allocH = buf.height;
        } else {
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, buf.width, buf.height, GL_RGBA, GL_UNSIGNED_BYTE, buf.rgba.data());
        }
        buf.dirty = false;
    }

    void notifySessionActive(JNIEnv* env, bool active) {
        if (env && bridgeObj && midXrSessionActive) {
            env->CallVoidMethod(bridgeObj, midXrSessionActive, active ? JNI_TRUE : JNI_FALSE);
        }
    }

    void pollEvents(JNIEnv* env) {
        XrEventDataBuffer ev{XR_TYPE_EVENT_DATA_BUFFER};
        while (xrPollEvent(xrInstance, &ev) == XR_SUCCESS) {
            if (ev.type == XR_TYPE_EVENT_DATA_SESSION_STATE_CHANGED) {
                auto* sc = reinterpret_cast<XrEventDataSessionStateChanged*>(&ev);
                sessionState = sc->state;
                if (sessionState == XR_SESSION_STATE_READY) {
                    XrSessionBeginInfo bi{XR_TYPE_SESSION_BEGIN_INFO};
                    bi.primaryViewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
                    if (XR_SUCCEEDED(xrBeginSession(xrSession, &bi)) && !sessionRunning) {
                        sessionRunning = true;
                        notifySessionActive(env, true);
                    }
                } else if (sessionState == XR_SESSION_STATE_STOPPING) {
                    if (sessionRunning) {
                        xrEndSession(xrSession);
                        sessionRunning = false;
                        notifySessionActive(env, false);
                    }
                } else if (sessionState == XR_SESSION_STATE_EXITING || sessionState == XR_SESSION_STATE_LOSS_PENDING) {
                    if (sessionRunning) {
                        sessionRunning = false;
                        notifySessionActive(env, false);
                    }
                    running.store(false);
                }
            }
            ev = {XR_TYPE_EVENT_DATA_BUFFER};
        }
    }

    void threadMain() {
        JNIEnv* env = nullptr;
        if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK) {
            LOGE("Failed to attach render thread to JVM");
            return;
        }

        if (!initEgl()) {
            notifyFailed(env, "EGL / OpenGL ES 3.0 컨텍스트 초기화 실패");
            vm->DetachCurrentThread();
            return;
        }
        if (!initOpenXr(env)) {
            destroyAll();
            vm->DetachCurrentThread();
            return;
        }
        initGlResources(env);

        auto prevTime = std::chrono::steady_clock::now();

        while (running.load()) {
            pollEvents(env);
            if (!sessionRunning) {
                std::this_thread::sleep_for(std::chrono::milliseconds(16));
                continue;
            }

            auto now = std::chrono::steady_clock::now();
            float dt = std::chrono::duration<float>(now - prevTime).count();
            prevTime = now;
            if (seekCooldown > 0.0f) seekCooldown -= dt;

            XrFrameWaitInfo waitInfo{XR_TYPE_FRAME_WAIT_INFO};
            XrFrameState frameState{XR_TYPE_FRAME_STATE};
            if (XR_FAILED(xrWaitFrame(xrSession, &waitInfo, &frameState))) continue;

            XrFrameBeginInfo beginInfo{XR_TYPE_FRAME_BEGIN_INFO};
            if (XR_FAILED(xrBeginFrame(xrSession, &beginInfo))) continue;

            std::vector<XrCompositionLayerBaseHeader*> layers;
            XrCompositionLayerProjection projLayer{XR_TYPE_COMPOSITION_LAYER_PROJECTION};
            std::vector<XrCompositionLayerProjectionView> projViews;
            bool passthroughActive = false;

            if (frameState.shouldRender) {
                // Pull latest decoded video frame from Media3 SurfaceTexture
                if (bridgeObj && midUpdateVideoFrame) {
                    env->CallVoidMethod(bridgeObj, midUpdateVideoFrame);
                }

                // Upload updated VR Control Panel & Subtitle bitmaps
                uploadTextureIfDirty(panelTex, panelMutex, panelBuf, panelAllocW, panelAllocH);
                uploadTextureIfDirty(subTex, subMutex, subBuf, subAllocW, subAllocH);
                float localTexMat[16];
                {
                    std::lock_guard<std::mutex> lock(texMatMutex);
                    memcpy(localTexMat, videoTexMatrix, sizeof(localTexMat));
                }

                VrConfig localCfg;
                {
                    std::lock_guard<std::mutex> lock(cfgMutex);
                    localCfg = cfg;
                    cfg.dirtyMesh = false;
                }
                updateScreenMesh(localCfg);

                // Sync & read view poses
                XrViewLocateInfo locateInfo{XR_TYPE_VIEW_LOCATE_INFO};
                locateInfo.viewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
                locateInfo.displayTime = frameState.predictedDisplayTime;
                locateInfo.space = appSpace;
                XrViewState viewState{XR_TYPE_VIEW_STATE};
                uint32_t outViewCount = 0;
                xrLocateViews(xrSession, &locateInfo, &viewState,
                              static_cast<uint32_t>(views.size()), &outViewCount, views.data());

                if (recenterRequested.exchange(false) && outViewCount > 0) {
                    Vec3 fwd = rotateByQuat(views[0].pose.orientation, {0, 0, -1});
                    recenterYaw = std::atan2(-fwd.x, -fwd.z);
                }

                // Sync OpenXR controller actions & handle laser ray hit-test against floating VR panel
                Vec3 panelPos = {
                    -std::sin(recenterYaw) * 1.95f,
                    -0.55f,
                    -std::cos(recenterYaw) * 1.95f
                };
                Vec3 rayStart[2], rayEnd[2];
                bool rayValid[2] = {false, false};
                bool anyHover = false, anyClick = false;
                bool handTriggerDown[2] = {false, false};
                int bestHand = -1;
                float bestU = 0.0f, bestV = 0.0f, bestDist = 999.0f;

                if (actionSet != XR_NULL_HANDLE) {
                    XrActiveActionSet active{actionSet, XR_NULL_PATH};
                    XrActionsSyncInfo syncInfo{XR_TYPE_ACTIONS_SYNC_INFO};
                    syncInfo.countActiveActionSets = 1;
                    syncInfo.activeActionSets = &active;
                    xrSyncActions(xrSession, &syncInfo);

                    logInteractionProfiles();

                    auto readBool = [&](XrAction a, XrPath sub = XR_NULL_PATH) {
                        XrActionStateGetInfo gi{XR_TYPE_ACTION_STATE_GET_INFO};
                        gi.action = a;
                        gi.subactionPath = sub;
                        XrActionStateBoolean st{XR_TYPE_ACTION_STATE_BOOLEAN};
                        xrGetActionStateBoolean(xrSession, &gi, &st);
                        return st.isActive && st.currentState;
                    };
                    auto readFloat = [&](XrAction a, XrPath sub, bool& active) {
                        XrActionStateGetInfo gi{XR_TYPE_ACTION_STATE_GET_INFO};
                        gi.action = a;
                        gi.subactionPath = sub;
                        XrActionStateFloat st{XR_TYPE_ACTION_STATE_FLOAT};
                        XrResult r = xrGetActionStateFloat(xrSession, &gi, &st);
                        active = XR_SUCCEEDED(r) && st.isActive;
                        return active ? st.currentState : 0.0f;
                    };

                    bool playBtn = readBool(playPauseAction);
                    if (playBtn && !prevPlayBtn) {
                        env->CallVoidMethod(bridgeObj, midControllerAction, 1);
                        pulseHaptic(1, 0.35f);
                    }
                    prevPlayBtn = playBtn;

                    bool menuBtn = readBool(menuAction);
                    if (menuBtn && !prevMenuBtn) {
                        env->CallVoidMethod(bridgeObj, midControllerAction, 2);
                        pulseHaptic(0, 0.35f);
                    }
                    prevMenuBtn = menuBtn;

                    bool backBtn = readBool(backAction);
                    if (backBtn && !prevBackBtn) {
                        env->CallVoidMethod(bridgeObj, midControllerAction, 10);
                        pulseHaptic(1, 0.5f);
                    }
                    prevBackBtn = backBtn;

                    bool gripBtn = readBool(gripAction);
                    if (gripBtn && !prevGripBtn) {
                        recenterRequested.store(true);
                        env->CallVoidMethod(bridgeObj, midControllerAction, 5);
                        pulseHaptic(1, 0.5f);
                    }
                    prevGripBtn = gripBtn;

                    for (int h = 0; h < 2; ++h) {
                        // Thumbstick is read as two FLOAT actions (x / y) so the PICO 4,
                        // PICO Ultra and Oculus profiles all accept the suggested bindings.
                        bool txActive = false, tyActive = false;
                        float tx = readFloat(thumbXAction, handPaths[h], txActive);
                        float ty = readFloat(thumbYAction, handPaths[h], tyActive);
                        if (txActive && seekCooldown <= 0.0f && std::fabs(tx) > 0.65f) {
                            // Hold-to-seek: repeat every 200 ms while the stick is held.
                            env->CallVoidMethod(bridgeObj, midControllerAction, tx > 0 ? 4 : 3);
                            seekCooldown = 0.2f;
                        } else if (tyActive && seekCooldown <= 0.0f && std::fabs(ty) > 0.65f) {
                            // Left stick Y = Volume, Right stick Y = Screen size (zoom).
                            int act = (h == 0)
                                ? (ty > 0 ? 6 : 7)   // vol + / -
                                : (ty > 0 ? 8 : 9);  // scale + / -
                            env->CallVoidMethod(bridgeObj, midControllerAction, act);
                            seekCooldown = 0.12f;
                        }

                        XrSpaceLocation loc{XR_TYPE_SPACE_LOCATION};
                        xrLocateSpace(handSpaces[h], appSpace, frameState.predictedDisplayTime, &loc);
                        bool trig = readBool(triggerClickAction, handPaths[h]);
                        bool clicked = trig && !prevTrigger[h];
                        prevTrigger[h] = trig;
                        handTriggerDown[h] = trig;

                        if (loc.locationFlags & XR_SPACE_LOCATION_POSITION_VALID_BIT) {
                            Vec3 orig = {loc.pose.position.x, loc.pose.position.y, loc.pose.position.z};
                            Vec3 dir = normalize(rotateByQuat(loc.pose.orientation, {0, 0, -1}));
                            rayStart[h] = orig;
                            rayEnd[h] = orig + dir * 3.5f;
                            rayValid[h] = true;

                            if (localCfg.panelVisible) {
                                float u = 0, v = 0, d = 0;
                                if (intersectPanelPlane(orig, dir, panelPos, recenterYaw, 2.05f, 0.96f, u, v, d)) {
                                    rayEnd[h] = orig + dir * d;
                                    if (d < bestDist) {
                                        bestDist = d;
                                        bestU = u;
                                        bestV = v;
                                        bestHand = h;
                                        anyHover = true;
                                        if (clicked) {
                                            anyClick = true;
                                            pulseHaptic(h, 0.55f);
                                        }
                                    }
                                }
                            } else if (clicked) {
                                // Clicking while hidden brings the VR control panel back!
                                env->CallVoidMethod(bridgeObj, midControllerAction, 2);
                            }
                        }
                    }
                    if (localCfg.panelVisible && bridgeObj && midPanelPointer) {
                        bool anyPressed = anyHover && bestHand >= 0 && handTriggerDown[bestHand];
                        env->CallVoidMethod(bridgeObj, midPanelPointer, bestU, bestV,
                                            anyHover ? JNI_TRUE : JNI_FALSE,
                                            anyClick ? JNI_TRUE : JNI_FALSE,
                                            anyPressed ? JNI_TRUE : JNI_FALSE);
                    }
                }

                // Render each eye
                projViews.resize(outViewCount, {XR_TYPE_COMPOSITION_LAYER_PROJECTION_VIEW});
                bool headLocked = localCfg.lockToHead &&
                    (localCfg.projection == PROJ_FLAT || localCfg.projection == PROJ_CURVED);
                Mat4 yawMat = Mat4::rotateY(recenterYaw);
                // Head-locked mode anchors the flat/curved screen to the viewer's head pose.
                Mat4 screenBase = headLocked
                    ? Mat4::fromQuatAndPos(views[0].pose.orientation, views[0].pose.position)
                    : yawMat;
                Mat4 tiltMat = Mat4::rotateX(localCfg.tiltDeg * 0.0174532925f);
                Mat4 screenModel = (localCfg.projection == PROJ_VR180 || localCfg.projection == PROJ_VR360 || localCfg.projection == PROJ_FISHEYE)
                    ? yawMat
                    : Mat4::multiply(
                        Mat4::multiply(
                            screenBase,
                            Mat4::translation(0.0f, localCfg.heightOffset, -localCfg.distance)
                        ),
                        tiltMat
                    );
                Mat4 panelModel = Mat4::multiply(
                    Mat4::translation(panelPos.x, panelPos.y, panelPos.z),
                    Mat4::rotateY(recenterYaw)
                );
                // Subtitle overlay follows the configured bottom margin (0.12 = default position).
                float subY = localCfg.heightOffset - 0.72f + (localCfg.subtitleMargin - 0.12f) * 3.0f;
                Mat4 subModel = Mat4::multiply(
                    Mat4::rotateY(recenterYaw),
                    Mat4::translation(0.0f, subY, -std::max(1.5f, localCfg.distance - 0.45f))
                );

                passthroughActive = localCfg.passthrough && supportsAlphaBlend;

                for (uint32_t eye = 0; eye < outViewCount; ++eye) {
                    auto& sc = swapchains[eye];
                    uint32_t imgIdx = 0;
                    XrSwapchainImageAcquireInfo acq{XR_TYPE_SWAPCHAIN_IMAGE_ACQUIRE_INFO};
                    xrAcquireSwapchainImage(sc.handle, &acq, &imgIdx);
                    XrSwapchainImageWaitInfo wi{XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO};
                    wi.timeout = XR_INFINITE_DURATION;
                    xrWaitSwapchainImage(sc.handle, &wi);

                    glBindFramebuffer(GL_FRAMEBUFFER, sc.fbos[imgIdx]);
                    glViewport(0, 0, sc.width, sc.height);
                    if (passthroughActive) {
                        // Transparent background: alpha 0 shows passthrough behind our layers.
                        glClearColor(0.0f, 0.0f, 0.0f, 0.0f);
                    } else {
                        float bg = 0.012f * (1.0f - localCfg.cinemaDim);
                        glClearColor(bg, bg, bg * 1.3f, 1.0f);
                    }
                    glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
                    glEnable(GL_DEPTH_TEST);

                    Mat4 viewMat = Mat4::invertRigid(Mat4::fromQuatAndPos(views[eye].pose.orientation, views[eye].pose.position));
                    Mat4 projMat = Mat4::projectionFromFov(views[eye].fov, 0.05f, 100.0f);
                    Mat4 vp = Mat4::multiply(projMat, viewMat);

                    // 0. Soft ambient cinema dome (hidden in 360 mode and passthrough)
                    if (!passthroughActive && localCfg.projection != PROJ_VR360 && backdropProg) {
                        glDepthMask(GL_FALSE);
                        glUseProgram(backdropProg);
                        Mat4 domeMvp = Mat4::multiply(vp, Mat4::rotateY(recenterYaw));
                        glUniformMatrix4fv(uBackdropMvp, 1, GL_FALSE, domeMvp.m);
                        glUniform1f(uBackdropDim, localCfg.cinemaDim);
                        domeMesh.draw();
                        glDepthMask(GL_TRUE);
                    }

                    // 1. Dark cinema stage floor with bounce glow (hidden in 360 mode and passthrough)
                    if (!passthroughActive && localCfg.projection != PROJ_VR360 && floorProg) {
                        glUseProgram(floorProg);
                        glUniformMatrix4fv(uFloorMvp, 1, GL_FALSE, vp.m);
                        glUniform1f(uFloorDim, localCfg.cinemaDim);
                        floorMesh.draw();
                    }

                    // 1.5 Sleek screen bezel behind Flat/Curved cinema screens
                    if ((localCfg.projection == PROJ_FLAT || localCfg.projection == PROJ_CURVED) && colorProg) {
                        glUseProgram(colorProg);
                        Mat4 bezelModel = Mat4::multiply(
                            Mat4::multiply(
                                screenBase,
                                Mat4::translation(0.0f, localCfg.heightOffset, -localCfg.distance - 0.03f)
                            ),
                            tiltMat
                        );
                        Mat4 bezelMvp = Mat4::multiply(vp, bezelModel);
                        glUniformMatrix4fv(uColorMvp, 1, GL_FALSE, bezelMvp.m);
                        glUniform4f(uColorVal, 0.06f, 0.09f, 0.14f, 1.0f);
                        bezelMesh.draw();
                    }

                    // 2. Video screen / hemisphere / sphere with CAS-style mild sharpening
                    if (videoProg) {
                        glUseProgram(videoProg);
                        Mat4 mvp = Mat4::multiply(vp, screenModel);
                        glUniformMatrix4fv(uVideoMvp, 1, GL_FALSE, mvp.m);
                        glUniformMatrix4fv(uVideoTexMatrix, 1, GL_FALSE, localTexMat);
                        glActiveTexture(GL_TEXTURE0);
                        glBindTexture(GL_TEXTURE_EXTERNAL_OES, videoTex);
                        glUniform1i(uVideoTex, 0);
                        glUniform1i(uVideoEye, static_cast<int>(eye));
                        glUniform1i(uVideoStereo, localCfg.stereo);
                        glUniform2f(uVideoTexel, 1.0f / std::max(1.0f, localCfg.videoTexW), 1.0f / std::max(1.0f, localCfg.videoTexH));
                        glUniform1f(uVideoSharp, localCfg.sharpness);
                        glUniform1i(uVideoProj, localCfg.projection);
                        glUniform1f(uVideoFishFov, 3.14159265f);
                        glUniform1f(uVideoSat, localCfg.saturation);
                        // Warm (+1) lifts red / lowers blue, cool (-1) the opposite, luma preserved.
                        float ct = localCfg.colorTemp;
                        glUniform3f(uVideoGain, 1.0f + 0.12f * ct, 1.0f, 1.0f - 0.12f * ct);
                        screenMesh.draw();
                    }

                    // 3. Subtitles overlay quad
                    glEnable(GL_BLEND);
                    glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
                    if (panelProg && hasSubTexture.load()) {
                        glDepthMask(GL_FALSE);
                        glUseProgram(panelProg);
                        Mat4 subMvp = Mat4::multiply(vp, subModel);
                        glUniformMatrix4fv(uPanelMvp, 1, GL_FALSE, subMvp.m);
                        glActiveTexture(GL_TEXTURE0);
                        glBindTexture(GL_TEXTURE_2D, subTex);
                        glUniform1i(uPanelTex, 0);
                        glUniform1f(uPanelAlpha, 1.0f);
                        subMesh.draw();
                        glDepthMask(GL_TRUE);
                    }

                    // 4. Floating VR Control Panel
                    if (localCfg.panelVisible && panelProg) {
                        glUseProgram(panelProg);
                        Mat4 panelMvp = Mat4::multiply(vp, panelModel);
                        glUniformMatrix4fv(uPanelMvp, 1, GL_FALSE, panelMvp.m);
                        glActiveTexture(GL_TEXTURE0);
                        glBindTexture(GL_TEXTURE_2D, panelTex);
                        glUniform1i(uPanelTex, 0);
                        glUniform1f(uPanelAlpha, 0.96f);
                        panelMesh.draw();
                    }

                    // 5. Controller laser rays
                    if (colorProg && localCfg.panelVisible) {
                        glUseProgram(colorProg);
                        glUniformMatrix4fv(uColorMvp, 1, GL_FALSE, vp.m);
                        glUniform4f(uColorVal, 0.31f, 0.76f, 0.97f, 0.85f);
                        glLineWidth(2.5f);
                        for (int h = 0; h < 2; ++h) {
                            if (!rayValid[h]) continue;
                            float pts[6] = {
                                rayStart[h].x, rayStart[h].y, rayStart[h].z,
                                rayEnd[h].x, rayEnd[h].y, rayEnd[h].z
                            };
                            glBindVertexArray(rayVao);
                            glBindBuffer(GL_ARRAY_BUFFER, rayVbo);
                            glBufferSubData(GL_ARRAY_BUFFER, 0, sizeof(pts), pts);
                            glDrawArrays(GL_LINES, 0, 2);
                        }
                        glBindVertexArray(0);
                    }

                    glDisable(GL_BLEND);

                    XrSwapchainImageReleaseInfo rel{XR_TYPE_SWAPCHAIN_IMAGE_RELEASE_INFO};
                    xrReleaseSwapchainImage(sc.handle, &rel);

                    projViews[eye].pose = views[eye].pose;
                    projViews[eye].fov = views[eye].fov;
                    projViews[eye].subImage.swapchain = sc.handle;
                    projViews[eye].subImage.imageRect.offset = {0, 0};
                    projViews[eye].subImage.imageRect.extent = {sc.width, sc.height};
                }

                projLayer.space = appSpace;
                projLayer.viewCount = static_cast<uint32_t>(projViews.size());
                projLayer.views = projViews.data();
                projLayer.layerFlags = passthroughActive ? XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT : 0;
                layers.push_back(reinterpret_cast<XrCompositionLayerBaseHeader*>(&projLayer));
            }

            XrFrameEndInfo endInfo{XR_TYPE_FRAME_END_INFO};
            endInfo.displayTime = frameState.predictedDisplayTime;
            endInfo.environmentBlendMode = passthroughActive
                ? XR_ENVIRONMENT_BLEND_MODE_ALPHA_BLEND
                : XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
            endInfo.layerCount = static_cast<uint32_t>(layers.size());
            endInfo.layers = layers.empty() ? nullptr : layers.data();
            xrEndFrame(xrSession, &endInfo);
        }

        destroyAll();
        vm->DetachCurrentThread();
    }

    void destroyAll() {
        screenMesh.destroy();
        bezelMesh.destroy();
        panelMesh.destroy();
        subMesh.destroy();
        floorMesh.destroy();
        domeMesh.destroy();
        if (backdropProg) { glDeleteProgram(backdropProg); backdropProg = 0; }
        if (videoTex) { glDeleteTextures(1, &videoTex); videoTex = 0; }
        if (panelTex) { glDeleteTextures(1, &panelTex); panelTex = 0; }
        if (subTex) { glDeleteTextures(1, &subTex); subTex = 0; }
        if (rayVbo) { glDeleteBuffers(1, &rayVbo); rayVbo = 0; }
        if (rayVao) { glDeleteVertexArrays(1, &rayVao); rayVao = 0; }
        if (videoProg) { glDeleteProgram(videoProg); videoProg = 0; }
        if (panelProg) { glDeleteProgram(panelProg); panelProg = 0; }
        if (colorProg) { glDeleteProgram(colorProg); colorProg = 0; }
        if (floorProg) { glDeleteProgram(floorProg); floorProg = 0; }

        for (auto& sc : swapchains) {
            if (!sc.fbos.empty()) glDeleteFramebuffers(static_cast<GLsizei>(sc.fbos.size()), sc.fbos.data());
            if (!sc.depthRbos.empty()) glDeleteRenderbuffers(static_cast<GLsizei>(sc.depthRbos.size()), sc.depthRbos.data());
            if (sc.handle != XR_NULL_HANDLE) xrDestroySwapchain(sc.handle);
        }
        swapchains.clear();

        for (int i = 0; i < 2; ++i) {
            if (handSpaces[i] != XR_NULL_HANDLE) { xrDestroySpace(handSpaces[i]); handSpaces[i] = XR_NULL_HANDLE; }
        }
        if (actionSet != XR_NULL_HANDLE) { xrDestroyActionSet(actionSet); actionSet = XR_NULL_HANDLE; }
        if (appSpace != XR_NULL_HANDLE) { xrDestroySpace(appSpace); appSpace = XR_NULL_HANDLE; }
        if (xrSession != XR_NULL_HANDLE) { xrDestroySession(xrSession); xrSession = XR_NULL_HANDLE; }
        if (xrInstance != XR_NULL_HANDLE) { xrDestroyInstance(xrInstance); xrInstance = XR_NULL_HANDLE; }

        if (eglDisplay != EGL_NO_DISPLAY) {
            eglMakeCurrent(eglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            if (eglSurface != EGL_NO_SURFACE) eglDestroySurface(eglDisplay, eglSurface);
            if (eglContext != EGL_NO_CONTEXT) eglDestroyContext(eglDisplay, eglContext);
            eglTerminate(eglDisplay);
            eglDisplay = EGL_NO_DISPLAY;
            eglSurface = EGL_NO_SURFACE;
            eglContext = EGL_NO_CONTEXT;
        }
    }
};

static XrPlayerEngine* gEngine = nullptr;

static void copyBitmapToBuffer(JNIEnv* env, jobject bitmap, std::mutex& mtx, PixelBuffer& buf) {
    if (!bitmap) return;
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return;
    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) return;

    size_t byteSize = static_cast<size_t>(info.stride) * info.height;
    std::lock_guard<std::mutex> lock(mtx);
    buf.width = static_cast<int>(info.width);
    buf.height = static_cast<int>(info.height);
    buf.rgba.resize(static_cast<size_t>(info.width) * info.height * 4);
    const auto* src = static_cast<const uint8_t*>(pixels);
    for (uint32_t y = 0; y < info.height; ++y) {
        memcpy(buf.rgba.data() + static_cast<size_t>(y) * info.width * 4,
               src + static_cast<size_t>(y) * info.stride,
               static_cast<size_t>(info.width) * 4);
    }
    buf.dirty = true;
    AndroidBitmap_unlockPixels(env, bitmap);
    (void)byteSize;
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_shynivr_pico_vr_NativeXrBridge_nativeStart(JNIEnv* env, jobject thiz, jobject activity) {
    if (gEngine) {
        gEngine->stop(env);
        delete gEngine;
        gEngine = nullptr;
    }
    gEngine = new XrPlayerEngine();
    return gEngine->start(env, activity, thiz) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_shynivr_pico_vr_NativeXrBridge_nativeStop(JNIEnv* env, jobject /*thiz*/) {
    if (!gEngine) return;
    gEngine->stop(env);
    delete gEngine;
    gEngine = nullptr;
}

JNIEXPORT void JNICALL
Java_com_shynivr_pico_vr_NativeXrBridge_nativeSetConfig(
    JNIEnv* /*env*/, jobject /*thiz*/,
    jint projection, jint stereo,
    jfloat distance, jfloat scale, jfloat heightOffset, jfloat curvature,
    jfloat cinemaDim, jboolean panelVisible, jboolean passthrough, jboolean lockToHead,
    jfloat subtitleMargin, jfloat tiltDeg, jfloat saturation, jfloat colorTemp
) {
    if (!gEngine) return;
    std::lock_guard<std::mutex> lock(gEngine->cfgMutex);
    gEngine->cfg.projection = projection;
    gEngine->cfg.stereo = stereo;
    gEngine->cfg.distance = distance;
    gEngine->cfg.scale = scale;
    gEngine->cfg.heightOffset = heightOffset;
    gEngine->cfg.curvature = curvature;
    gEngine->cfg.cinemaDim = cinemaDim;
    gEngine->cfg.panelVisible = (panelVisible == JNI_TRUE);
    gEngine->cfg.passthrough = (passthrough == JNI_TRUE);
    gEngine->cfg.lockToHead = (lockToHead == JNI_TRUE);
    gEngine->cfg.subtitleMargin = subtitleMargin;
    gEngine->cfg.tiltDeg = tiltDeg;
    gEngine->cfg.saturation = saturation;
    gEngine->cfg.colorTemp = colorTemp;
    gEngine->cfg.dirtyMesh = true;
}

JNIEXPORT void JNICALL
Java_com_shynivr_pico_vr_NativeXrBridge_nativeSetVideoSize(JNIEnv* /*env*/, jobject /*thiz*/, jint w, jint h, jfloat aspect) {
    if (!gEngine) return;
    std::lock_guard<std::mutex> lock(gEngine->cfgMutex);
    if (w > 0 && h > 0) {
        gEngine->cfg.videoTexW = static_cast<float>(w);
        gEngine->cfg.videoTexH = static_cast<float>(h);
    }
    if (aspect > 0.2f && aspect < 5.0f) {
        gEngine->cfg.videoAspect = aspect;
        gEngine->cfg.dirtyMesh = true;
    }
}

JNIEXPORT void JNICALL
Java_com_shynivr_pico_vr_NativeXrBridge_nativeSetSharpness(JNIEnv* /*env*/, jobject /*thiz*/, jfloat sharpness) {
    if (!gEngine) return;
    std::lock_guard<std::mutex> lock(gEngine->cfgMutex);
    gEngine->cfg.sharpness = std::max(0.0f, std::min(1.0f, sharpness));
}

JNIEXPORT void JNICALL
Java_com_shynivr_pico_vr_NativeXrBridge_nativeRecenter(JNIEnv* /*env*/, jobject /*thiz*/) {
    if (!gEngine) return;
    gEngine->recenterRequested.store(true);
}

JNIEXPORT void JNICALL
Java_com_shynivr_pico_vr_NativeXrBridge_nativeUploadPanelBitmap(JNIEnv* env, jobject /*thiz*/, jobject bitmap) {
    if (!gEngine) return;
    copyBitmapToBuffer(env, bitmap, gEngine->panelMutex, gEngine->panelBuf);
}

JNIEXPORT void JNICALL
Java_com_shynivr_pico_vr_NativeXrBridge_nativeUploadSubtitleBitmap(JNIEnv* env, jobject /*thiz*/, jobject bitmap) {
    if (!gEngine) return;
    copyBitmapToBuffer(env, bitmap, gEngine->subMutex, gEngine->subBuf);
    gEngine->hasSubTexture.store(true);
}

JNIEXPORT void JNICALL
Java_com_shynivr_pico_vr_NativeXrBridge_nativeSetVideoTexMatrix(JNIEnv* env, jobject /*thiz*/, jfloatArray matrix) {
    if (!gEngine || !matrix) return;
    if (env->GetArrayLength(matrix) < 16) return;
    std::lock_guard<std::mutex> lock(gEngine->texMatMutex);
    env->GetFloatArrayRegion(matrix, 0, 16, gEngine->videoTexMatrix);
}

} // extern "C"
