#version 460 core
// Iris Voxy 不透明远景地形顶点着色器，附加输出光图、染色与材质 ID。

#define QUAD_BUFFER_BINDING 1
#define MODEL_BUFFER_BINDING 3
#define MODEL_COLOUR_BUFFER_BINDING 4
#define POSITION_SCRATCH_BINDING 5
#define LIGHTING_SAMPLER_BINDING 9
#define VERT_ID gl_VertexIndex
#define BASE_INSTANCE gl_InstanceIndex

#include "format/quad.glsl"
#include "format/material.glsl"
#include "interface/surface.glsl"
#include "interface/commands.glsl"
#include "interface/residency.glsl"
#include "surface/quad_input.glsl"
#include "surface/quad_attributes.glsl"
#include "surface/quad_geometry.glsl"

layout(location = 0) out flat uvec4 interData;
layout(location = 1) out vec2 uv;
layout(location = 2) out flat vec2 voxyLightMap;
layout(location = 3) out flat vec4 voxyTint;
layout(location = 4) out flat uint voxyCustomId;

vec2 taaShift();

void main() {
    taaOffset = taaShift();

    QuadData quad;
    Quad rawQuad = quadData[uint(VERT_ID) >> 2];
    uvec2 pos = positionBuffer[BASE_INSTANCE];
    bool provoking = (VERT_ID & 3) == 1;
    setupQuad(quad, rawQuad, pos, provoking);

    uint cornerId = VERT_ID & 3;
    gl_Position = getQuadCornerPos(quad, cornerId);
    uv = getCornerUV(quad, cornerId);
    interData = quad.attributeData;

    if (provoking) {
        uint modelId = extractStateId(rawQuad);
        voxyCustomId = modelData[modelId].customId;
        voxyLightMap = getLightmapUv(extractLightId(rawQuad));
        uint tintBits = quad.attributeData.z;
        if (tintBits != 0u) {
            voxyTint = vec4(
                    float((tintBits >> 16) & 0xFFu) / 255.0,
                    float((tintBits >> 8) & 0xFFu) / 255.0,
                    float(tintBits & 0xFFu) / 255.0,
                    1.0);
        } else {
            voxyTint = vec4(1.0);
        }
    }
}

vec2 taaShift() { return vec2(0.0); }
