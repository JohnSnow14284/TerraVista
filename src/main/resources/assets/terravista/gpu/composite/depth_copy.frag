#version 460 core

layout(binding = 0) uniform sampler2D srcDepth;

void main() {
    gl_FragDepth = texelFetch(srcDepth, ivec2(gl_FragCoord.xy), 0).r;
}
