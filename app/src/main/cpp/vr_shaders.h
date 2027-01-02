#pragma once

static const char* kVideoVertexShader = R"(#version 300 es
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec2 aUv;
uniform mat4 uMvp;
uniform mat4 uTexMatrix;
out vec2 vUv;
void main() {
    vUv = (uTexMatrix * vec4(aUv, 0.0, 1.0)).xy;
    gl_Position = uMvp * vec4(aPos, 1.0);
}
)";

static const char* kVideoFragmentShader = R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 vUv;
uniform samplerExternalOES uTex;
uniform int uEye;        // 0 = left, 1 = right
uniform int uStereoMode; // 0=MONO, 1=SBS, 2=OU, 3=SBS_SWAP, 4=OU_SWAP
uniform vec2 uTexelSize; // 1.0 / videoResolution
uniform float uSharpness; // 0.0 .. 1.0 (CAS-style unsharp)
out vec4 fragColor;

vec2 mapEyeUv(vec2 uv, int eye, int mode) {
    int effEye = eye;
    if (mode == 3 || mode == 4) effEye = 1 - eye;
    vec2 outUv = uv;
    if (mode == 1 || mode == 3) {
        outUv.x = uv.x * 0.5 + (effEye == 1 ? 0.5 : 0.0);
    } else if (mode == 2 || mode == 4) {
        // Top-bottom (OU): left eye is the top half of the frame (v = 1 is the top).
        outUv.y = uv.y * 0.5 + (effEye == 0 ? 0.5 : 0.0);
    }
    return outUv;
}

void main() {
    vec2 uv = mapEyeUv(vUv, uEye, uStereoMode);
    vec3 c = texture(uTex, uv).rgb;
    if (uSharpness > 0.01) {
        vec2 dx = vec2(uTexelSize.x, 0.0);
        vec2 dy = vec2(0.0, uTexelSize.y);
        vec3 blur = (
            texture(uTex, uv + dx).rgb +
            texture(uTex, uv - dx).rgb +
            texture(uTex, uv + dy).rgb +
            texture(uTex, uv - dy).rgb
        ) * 0.25;
        vec3 sharp = c + (c - blur) * (uSharpness * 1.15);
        c = clamp(sharp, 0.0, 1.0);
    }
    fragColor = vec4(c, 1.0);
}
)";

static const char* kPanelVertexShader = R"(#version 300 es
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec2 aUv;
uniform mat4 uMvp;
out vec2 vUv;
void main() {
    vUv = aUv;
    gl_Position = uMvp * vec4(aPos, 1.0);
}
)";

static const char* kPanelFragmentShader = R"(#version 300 es
precision mediump float;
in vec2 vUv;
uniform sampler2D uTex;
uniform float uAlpha;
out vec4 fragColor;
void main() {
    vec4 c = texture(uTex, vUv);
    fragColor = vec4(c.rgb, c.a * uAlpha);
}
)";

static const char* kColorVertexShader = R"(#version 300 es
layout(location = 0) in vec3 aPos;
uniform mat4 uMvp;
void main() {
    gl_Position = uMvp * vec4(aPos, 1.0);
}
)";

static const char* kColorFragmentShader = R"(#version 300 es
precision mediump float;
uniform vec4 uColor;
out vec4 fragColor;
void main() {
    fragColor = uColor;
}
)";

// Sleek dark cinema stage floor with subtle radial screen bounce light & soft reflection feel
static const char* kFloorVertexShader = R"(#version 300 es
layout(location = 0) in vec3 aPos;
uniform mat4 uMvp;
out vec2 vWorldXZ;
void main() {
    vWorldXZ = aPos.xz;
    gl_Position = uMvp * vec4(aPos, 1.0);
}
)";

static const char* kFloorFragmentShader = R"(#version 300 es
precision mediump float;
in vec2 vWorldXZ;
uniform float uDim;
out vec4 fragColor;
void main() {
    float r = length(vWorldXZ);
    float ambient = max(0.0, 1.0 - smoothstep(0.0, 16.0, r));
    // Soft spotlight pool in front of viewer toward the screen (-Z)
    vec2 screenPoolPos = vec2(vWorldXZ.x * 0.55, (vWorldXZ.y + 3.2) * 0.45);
    float pool = exp(-dot(screenPoolPos, screenPoolPos) * 0.42);
    // Subtle concentric theater aisle rings
    float ring = smoothstep(0.96, 1.0, abs(cos(r * 1.4))) * 0.035;
    float brightness = (1.0 - 0.82 * uDim);
    vec3 base = vec3(0.035, 0.045, 0.075) * ambient;
    vec3 bounce = vec3(0.11, 0.21, 0.36) * pool * 0.55;
    vec3 rim = vec3(0.18, 0.35, 0.55) * ring * ambient;
    fragColor = vec4((base + bounce + rim) * brightness, 1.0);
}
)";

// Soft ambient backdrop dome behind the cinema screen (eliminates harsh flat void)
static const char* kBackdropVertexShader = R"(#version 300 es
layout(location = 0) in vec3 aPos;
uniform mat4 uMvp;
out vec3 vDir;
void main() {
    vDir = normalize(aPos);
    gl_Position = uMvp * vec4(aPos, 1.0);
}
)";

static const char* kBackdropFragmentShader = R"(#version 300 es
precision mediump float;
in vec3 vDir;
uniform float uDim;
out vec4 fragColor;
void main() {
    float horizon = 1.0 - clamp(abs(vDir.y) * 1.8, 0.0, 1.0);
    float forwardGlow = pow(max(0.0, -vDir.z), 4.0) * horizon;
    float brightness = 1.0 - 0.88 * uDim;
    vec3 top = vec3(0.012, 0.016, 0.032);
    vec3 hor = vec3(0.045, 0.068, 0.125);
    vec3 col = mix(top, hor, pow(horizon, 2.2)) + vec3(0.08, 0.16, 0.30) * forwardGlow * 0.6;
    fragColor = vec4(col * brightness, 1.0);
}
)";
