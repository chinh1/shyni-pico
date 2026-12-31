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
precision mediump float;
in vec2 vUv;
uniform samplerExternalOES uTex;
uniform int uEye;        // 0 = left, 1 = right
uniform int uStereoMode; // 0=MONO, 1=SBS, 2=OU, 3=SBS_SWAP, 4=OU_SWAP
out vec4 fragColor;

void main() {
    vec2 uv = vUv;
    int effEye = uEye;
    if (uStereoMode == 3 || uStereoMode == 4) {
        effEye = 1 - uEye;
    }
    if (uStereoMode == 1 || uStereoMode == 3) {
        uv.x = uv.x * 0.5 + (effEye == 1 ? 0.5 : 0.0);
    } else if (uStereoMode == 2 || uStereoMode == 4) {
        uv.y = uv.y * 0.5 + (effEye == 1 ? 0.5 : 0.0);
    }
    fragColor = texture(uTex, uv);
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

// Subtle dark cinema room floor grid for spatial comfort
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
    float dist = length(vWorldXZ);
    float fade = 1.0 - smoothstep(1.5, 14.0, dist);
    vec2 g = abs(fract(vWorldXZ - 0.5) - 0.5) / max(fwidth(vWorldXZ), 0.001);
    float line = 1.0 - min(min(g.x, g.y), 1.0);
    float intensity = (0.04 + line * 0.08) * fade * (1.0 - 0.65 * uDim);
    fragColor = vec4(vec3(0.28, 0.48, 0.72) * intensity, 1.0);
}
)";
