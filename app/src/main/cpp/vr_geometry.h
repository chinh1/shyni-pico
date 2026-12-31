#pragma once
#include <GLES3/gl3.h>
#include <vector>
#include <cmath>
#include <cstdint>

struct Mesh {
    GLuint vao = 0;
    GLuint vbo = 0;
    GLuint ebo = 0;
    GLsizei indexCount = 0;

    void upload(const std::vector<float>& verts, const std::vector<uint32_t>& indices) {
        if (vao == 0) glGenVertexArrays(1, &vao);
        if (vbo == 0) glGenBuffers(1, &vbo);
        if (ebo == 0) glGenBuffers(1, &ebo);
        glBindVertexArray(vao);
        glBindBuffer(GL_ARRAY_BUFFER, vbo);
        glBufferData(GL_ARRAY_BUFFER, verts.size() * sizeof(float), verts.data(), GL_STATIC_DRAW);
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ebo);
        glBufferData(GL_ELEMENT_ARRAY_BUFFER, indices.size() * sizeof(uint32_t), indices.data(), GL_STATIC_DRAW);
        // pos (3) + uv (2)
        glEnableVertexAttribArray(0);
        glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, 5 * sizeof(float), (void*)0);
        glEnableVertexAttribArray(1);
        glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 5 * sizeof(float), (void*)(3 * sizeof(float)));
        glBindVertexArray(0);
        indexCount = static_cast<GLsizei>(indices.size());
    }

    void draw() const {
        if (vao == 0 || indexCount == 0) return;
        glBindVertexArray(vao);
        glDrawElements(GL_TRIANGLES, indexCount, GL_UNSIGNED_INT, nullptr);
        glBindVertexArray(0);
    }

    void destroy() {
        if (ebo) { glDeleteBuffers(1, &ebo); ebo = 0; }
        if (vbo) { glDeleteBuffers(1, &vbo); vbo = 0; }
        if (vao) { glDeleteVertexArrays(1, &vao); vao = 0; }
        indexCount = 0;
    }
};

inline void buildFlatQuad(Mesh& mesh, float width, float height, bool flipV = false) {
    float hw = width * 0.5f, hh = height * 0.5f;
    float vTop = flipV ? 0.0f : 1.0f;
    float vBot = flipV ? 1.0f : 0.0f;
    std::vector<float> verts = {
        -hw,  hh, 0.0f, 0.0f, vTop,
        -hw, -hh, 0.0f, 0.0f, vBot,
         hw, -hh, 0.0f, 1.0f, vBot,
         hw,  hh, 0.0f, 1.0f, vTop
    };
    std::vector<uint32_t> idx = {0, 1, 2, 0, 2, 3};
    mesh.upload(verts, idx);
}

inline void buildCurvedScreen(Mesh& mesh, float width, float height, float curvature, bool flipV = false) {
    const int segsX = 48;
    const int segsY = 4;
    if (curvature < 0.02f) {
        buildFlatQuad(mesh, width, height, flipV);
        return;
    }
    // Map curvature [0..1] to arc angle [0..115 deg]
    float arcRad = (curvature * 115.0f) * (float(M_PI) / 180.0f);
    float radius = width / arcRad;
    std::vector<float> verts;
    std::vector<uint32_t> idx;
    for (int y = 0; y <= segsY; ++y) {
        float ty = float(y) / segsY;
        float py = (0.5f - ty) * height;
        float v = flipV ? ty : (1.0f - ty);
        for (int x = 0; x <= segsX; ++x) {
            float tx = float(x) / segsX;
            float angle = (tx - 0.5f) * arcRad;
            float px = std::sin(angle) * radius;
            float pz = (1.0f - std::cos(angle)) * radius; // curves toward viewer (+Z)
            verts.push_back(px);
            verts.push_back(py);
            verts.push_back(pz);
            verts.push_back(tx);
            verts.push_back(v);
        }
    }
    for (int y = 0; y < segsY; ++y) {
        for (int x = 0; x < segsX; ++x) {
            uint32_t a = y * (segsX + 1) + x;
            uint32_t b = a + 1;
            uint32_t c = a + (segsX + 1);
            uint32_t d = c + 1;
            idx.insert(idx.end(), {a, c, d, a, d, b});
        }
    }
    mesh.upload(verts, idx);
}

inline void buildSphereMesh(Mesh& mesh, float radius, float horizFovDeg, int segsX = 64, int segsY = 48) {
    float fovRad = horizFovDeg * (float(M_PI) / 180.0f);
    float startAz = -fovRad * 0.5f;
    std::vector<float> verts;
    std::vector<uint32_t> idx;
    for (int y = 0; y <= segsY; ++y) {
        float ty = float(y) / segsY;
        float phi = (ty - 0.5f) * float(M_PI); // -pi/2 .. +pi/2
        float cp = std::cos(phi), sp = std::sin(phi);
        for (int x = 0; x <= segsX; ++x) {
            float tx = float(x) / segsX;
            float theta = startAz + tx * fovRad;
            float px = std::sin(theta) * cp * radius;
            float py = -sp * radius;
            float pz = -std::cos(theta) * cp * radius;
            verts.push_back(px);
            verts.push_back(py);
            verts.push_back(pz);
            verts.push_back(tx);
            verts.push_back(1.0f - ty); // SurfaceTexture v=0 is bottom
        }
    }
    for (int y = 0; y < segsY; ++y) {
        for (int x = 0; x < segsX; ++x) {
            uint32_t a = y * (segsX + 1) + x;
            uint32_t b = a + 1;
            uint32_t c = a + (segsX + 1);
            uint32_t d = c + 1;
            // Inward winding
            idx.insert(idx.end(), {a, b, d, a, d, c});
        }
    }
    mesh.upload(verts, idx);
}

inline void buildFloorPlane(Mesh& mesh, float halfSize, float yLevel) {
    std::vector<float> verts = {
        -halfSize, yLevel, -halfSize, 0.0f, 0.0f,
        -halfSize, yLevel,  halfSize, 0.0f, 1.0f,
         halfSize, yLevel,  halfSize, 1.0f, 1.0f,
         halfSize, yLevel, -halfSize, 1.0f, 0.0f
    };
    std::vector<uint32_t> idx = {0, 1, 2, 0, 2, 3};
    mesh.upload(verts, idx);
}
