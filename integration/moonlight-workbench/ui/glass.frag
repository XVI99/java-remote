#version 440

layout(location = 0) in vec2 qt_TexCoord0;
layout(location = 0) out vec4 color;
layout(binding = 1) uniform sampler2D sampleTexture;

layout(std140, binding = 0) uniform Glass {
    mat4 qt_Matrix;
    float qt_Opacity;
    vec2 paneSize;
    float cornerRadius;
    float sampleInset;
    float shadowInset;
    vec4 tintColor;
};

float roundedBox(vec2 point, vec2 extent, float radius)
{
    vec2 edge = abs(point) - extent + radius;
    return length(max(edge, 0.0)) + min(max(edge.x, edge.y), 0.0) - radius;
}

void main()
{
    vec2 position = qt_TexCoord0 * (paneSize + 2.0 * shadowInset) - shadowInset;
    vec2 center = position - paneSize * 0.5;
    vec2 extent = paneSize * 0.5;
    float radius = min(cornerRadius, min(extent.x, extent.y));
    float alpha = 1.0 - smoothstep(-0.75, 0.75, roundedBox(center, extent, radius));
    float shadowDistance = roundedBox(center - vec2(0.0, 5.0), extent, radius);
    float shadow = 0.44 * (1.0 - smoothstep(0.0, 18.0, shadowDistance));

    vec3 material = vec3(0.0);
    if (alpha > 0.0) {
        vec2 texel = 1.0 / (paneSize + 2.0 * sampleInset);
        vec2 uv = (position + sampleInset) * texel;
        vec2 x = vec2(8.0, 0.0) * texel;
        vec2 y = vec2(0.0, 8.0) * texel;
        vec3 frosted = texture(sampleTexture, uv).rgb * 0.16;
        frosted += (texture(sampleTexture, uv + x).rgb + texture(sampleTexture, uv - x).rgb
                  + texture(sampleTexture, uv + y).rgb + texture(sampleTexture, uv - y).rgb) * 0.11;
        frosted += (texture(sampleTexture, uv + x + y).rgb + texture(sampleTexture, uv - x + y).rgb
                  + texture(sampleTexture, uv + x - y).rgb + texture(sampleTexture, uv - x - y).rgb) * 0.0675;
        frosted += (texture(sampleTexture, uv + 2.0 * x).rgb + texture(sampleTexture, uv - 2.0 * x).rgb
                  + texture(sampleTexture, uv + 2.0 * y).rgb + texture(sampleTexture, uv - 2.0 * y).rgb) * 0.0325;
        material = mix(frosted, tintColor.rgb, 0.8);
    }
    color = vec4(material * alpha, alpha + shadow * (1.0 - alpha)) * qt_Opacity;
}
