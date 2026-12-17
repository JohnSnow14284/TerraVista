#version 460 core

layout(binding = 8) uniform sampler2D blockModelAtlas;
layout(binding = 10) uniform sampler2D depthTex;

layout(location = 0) in flat uvec4 interData;
layout(location = 1) in vec2 uv;
layout(location = 2) in flat vec2 voxyLightMap;
layout(location = 3) in flat vec4 voxyTint;
layout(location = 4) in flat uint voxyCustomId;

#ifdef TERRAVISTA_VULKAN_SAMPLE_MASK_DISCARD
#define TERRAVISTA_DISCARD_FRAGMENT() { gl_SampleMask[0] = 0; return; }
#else
#define TERRAVISTA_DISCARD_FRAGMENT() { discard; return; }
#endif

#include "interface/surface.glsl"
#include "interface/commands.glsl"
#include "interface/residency.glsl"
#include "surface/lightmap.glsl"
#include "depth/convention.glsl"
#include "surface/colour.glsl"

struct VoxyFragmentParameters {
    vec4 sampledColour;
    vec2 tile;
    vec2 uv;
    uint face;
    uint modelId;
    vec2 lightMap;
    vec4 tinting;
    uint customId;
};

#ifdef USE_REVERSE_Z
vec4 tv_voxy_fragCoord() {
    return vec4(gl_FragCoord.xy, 1.0 - gl_FragCoord.z, gl_FragCoord.w);
}
#define gl_FragCoord tv_voxy_fragCoord()
#endif

// __VOXY_OPAQUE_PATCH__

#ifdef USE_REVERSE_Z
#undef gl_FragCoord
#endif

void main() {
    #ifdef TERRAVISTA_VULKAN_SAMPLE_MASK_DISCARD
    gl_SampleMask[0] = 1;
    #endif

    vec2 tile;
    vec2 uv2 = modf(uv, tile) * (1.0 / (vec2(3.0, 2.0) * 256.0));
    vec2 texPos = uv2 + getBaseUV();
    vec4 colour;
    {
        vec2 uvSmol = uv * (1.0 / (vec2(3.0, 2.0) * 256.0));
        vec2 dx = dFdx(uvSmol);
        vec2 dy = dFdy(uvSmol);
        colour = textureGrad(blockModelAtlas, texPos, dx, dy);
    }

    #if !defined(TERRAVISTA_VULKAN_SAMPLE_MASK_DISCARD)
    if (gl_HelperInvocation) {
        return;
    }
    #endif

    if (any(notEqual(clamp(tile, vec2(0), vec2((interData.x >> 8) & 0xFu, (interData.x >> 12) & 0xFu)), tile))) {
        TERRAVISTA_DISCARD_FRAGMENT();
    }

    #ifdef TRANSLUCENT
    uint face = (interData.x >> 4) & 7u;
    if ((interData.w & (1u << 13)) != 0u
            && (face & 1u) == uint(gl_FrontFacing != ((face >> 1) != 0u))) {
        TERRAVISTA_DISCARD_FRAGMENT();
    }
    #endif

    if (DEPTH_SCALAR_COMPARE(gl_FragCoord.z, texelFetch(depthTex, ivec2(gl_FragCoord.xy), 0).r)) {
        TERRAVISTA_DISCARD_FRAGMENT();
    }

    #ifndef TRANSLUCENT
    uint foliage = (interData.w >> 11) & 3u;
    float cutoutAlpha = foliage == 2u ? colour.a : textureLod(blockModelAtlas, texPos, 0).a;
    colour.a = 1.0f;
    if (foliage != 1u && useDiscard() && cutoutAlpha <= (foliage == 2u ? 0.35f : 0.1f)) {
        TERRAVISTA_DISCARD_FRAGMENT();
    }
    #endif

    #if !defined(TERRAVISTA_VULKAN_SAMPLE_MASK_DISCARD)
    if (gl_HelperInvocation) {
        return;
    }
    #endif

    uint tintingFunction = tintingState();
    bool doTint = tintingFunction == 2u;
    if (tintingFunction == 1u) {
        vec4 tintTest = textureLod(blockModelAtlas, texPos, 0);
        if (abs(tintTest.r - tintTest.g) < 0.02f && abs(tintTest.g - tintTest.b) < 0.02f) {
            doTint = true;
        }
    }

    VoxyFragmentParameters parameters;
    parameters.sampledColour = colour;
    parameters.tile = tile;
    parameters.uv = uv;
    parameters.face = getFace();
    parameters.modelId = getModelId();
    parameters.lightMap = voxyLightMap;
    parameters.tinting = doTint ? voxyTint : vec4(1.0);
    parameters.customId = voxyCustomId;
    voxy_emitFragment(parameters);
}

#include "depth/release.glsl"
