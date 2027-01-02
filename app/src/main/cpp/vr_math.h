#pragma once
#include <cmath>
#include <cstring>
#include <openxr/openxr.h>

struct Vec3 {
    float x = 0.0f, y = 0.0f, z = 0.0f;
    Vec3 operator+(const Vec3& o) const { return {x + o.x, y + o.y, z + o.z}; }
    Vec3 operator-(const Vec3& o) const { return {x - o.x, y - o.y, z - o.z}; }
    Vec3 operator*(float s) const { return {x * s, y * s, z * s}; }
};

inline float dot(const Vec3& a, const Vec3& b) { return a.x * b.x + a.y * b.y + a.z * b.z; }
inline float length(const Vec3& a) { return std::sqrt(dot(a, a)); }
inline Vec3 normalize(const Vec3& a) {
    float l = length(a);
    return l > 1e-6f ? a * (1.0f / l) : Vec3{0, 0, -1};
}

inline Vec3 rotateByQuat(const XrQuaternionf& q, const Vec3& v) {
    float tx = 2.0f * (q.y * v.z - q.z * v.y);
    float ty = 2.0f * (q.z * v.x - q.x * v.z);
    float tz = 2.0f * (q.x * v.y - q.y * v.x);
    return {
        v.x + q.w * tx + (q.y * tz - q.z * ty),
        v.y + q.w * ty + (q.z * tx - q.x * tz),
        v.z + q.w * tz + (q.x * ty - q.y * tx)
    };
}

struct Mat4 {
    float m[16];

    static Mat4 identity() {
        Mat4 r{};
        r.m[0] = r.m[5] = r.m[10] = r.m[15] = 1.0f;
        return r;
    }

    static Mat4 multiply(const Mat4& a, const Mat4& b) {
        Mat4 r{};
        for (int c = 0; c < 4; ++c) {
            for (int row = 0; row < 4; ++row) {
                float sum = 0.0f;
                for (int k = 0; k < 4; ++k) {
                    sum += a.m[k * 4 + row] * b.m[c * 4 + k];
                }
                r.m[c * 4 + row] = sum;
            }
        }
        return r;
    }

    static Mat4 translation(float x, float y, float z) {
        Mat4 r = identity();
        r.m[12] = x; r.m[13] = y; r.m[14] = z;
        return r;
    }

    static Mat4 rotateY(float rad) {
        Mat4 r = identity();
        float c = std::cos(rad), s = std::sin(rad);
        r.m[0] = c; r.m[8] = s;
        r.m[2] = -s; r.m[10] = c;
        return r;
    }

    static Mat4 rotateX(float rad) {
        Mat4 r = identity();
        float c = std::cos(rad), s = std::sin(rad);
        r.m[5] = c; r.m[9] = -s;
        r.m[6] = s; r.m[10] = c;
        return r;
    }

    static Mat4 fromQuatAndPos(const XrQuaternionf& q, const XrVector3f& p) {
        float x2 = q.x + q.x, y2 = q.y + q.y, z2 = q.z + q.z;
        float xx = q.x * x2, xy = q.x * y2, xz = q.x * z2;
        float yy = q.y * y2, yz = q.y * z2, zz = q.z * z2;
        float wx = q.w * x2, wy = q.w * y2, wz = q.w * z2;
        Mat4 r = identity();
        r.m[0] = 1.0f - (yy + zz);
        r.m[1] = xy + wz;
        r.m[2] = xz - wy;
        r.m[4] = xy - wz;
        r.m[5] = 1.0f - (xx + zz);
        r.m[6] = yz + wx;
        r.m[8] = xz + wy;
        r.m[9] = yz - wx;
        r.m[10] = 1.0f - (xx + yy);
        r.m[12] = p.x;
        r.m[13] = p.y;
        r.m[14] = p.z;
        return r;
    }

    static Mat4 invertRigid(const Mat4& a) {
        Mat4 r = identity();
        // Transpose 3x3
        r.m[0] = a.m[0]; r.m[1] = a.m[4]; r.m[2] = a.m[8];
        r.m[4] = a.m[1]; r.m[5] = a.m[5]; r.m[6] = a.m[9];
        r.m[8] = a.m[2]; r.m[9] = a.m[6]; r.m[10] = a.m[10];
        float tx = -a.m[12], ty = -a.m[13], tz = -a.m[14];
        r.m[12] = r.m[0] * tx + r.m[4] * ty + r.m[8] * tz;
        r.m[13] = r.m[1] * tx + r.m[5] * ty + r.m[9] * tz;
        r.m[14] = r.m[2] * tx + r.m[6] * ty + r.m[10] * tz;
        return r;
    }

    static Mat4 projectionFromFov(const XrFovf& fov, float nearZ, float farZ) {
        float tanL = std::tan(fov.angleLeft);
        float tanR = std::tan(fov.angleRight);
        float tanD = std::tan(fov.angleDown);
        float tanU = std::tan(fov.angleUp);
        float w = tanR - tanL;
        float h = tanU - tanD;
        Mat4 r{};
        r.m[0] = 2.0f / w;
        r.m[5] = 2.0f / h;
        r.m[8] = (tanR + tanL) / w;
        r.m[9] = (tanU + tanD) / h;
        r.m[10] = -(farZ + nearZ) / (farZ - nearZ);
        r.m[11] = -1.0f;
        r.m[14] = -(2.0f * farZ * nearZ) / (farZ - nearZ);
        return r;
    }
};

// Intersect ray (origin, dir) in world space with a vertical quad centered at `center`,
// facing +Z rotated around Y by `yawRad`, width `w`, height `h`.
// Returns true if hit and outputs normalized UI coords u=[0..1 left->right], v=[0..1 top->bottom].
inline bool intersectPanelPlane(
    const Vec3& rayOrig, const Vec3& rayDir,
    const Vec3& center, float yawRad, float w, float h,
    float& outU, float& outV, float& outDist
) {
    float c = std::cos(-yawRad), s = std::sin(-yawRad);
    Vec3 rel = rayOrig - center;
    Vec3 lo = {rel.x * c + rel.z * s, rel.y, -rel.x * s + rel.z * c};
    Vec3 ld = {rayDir.x * c + rayDir.z * s, rayDir.y, -rayDir.x * s + rayDir.z * c};
    if (std::fabs(ld.z) < 1e-5f) return false;
    float t = -lo.z / ld.z;
    if (t <= 0.05f || t > 20.0f) return false;
    float hx = lo.x + ld.x * t;
    float hy = lo.y + ld.y * t;
    if (std::fabs(hx) > w * 0.5f || std::fabs(hy) > h * 0.5f) return false;
    outU = (hx / w) + 0.5f;
    outV = 0.5f - (hy / h);
    outDist = t;
    return true;
}
