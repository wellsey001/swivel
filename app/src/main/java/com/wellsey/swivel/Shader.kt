package com.wellsey.swivel

/**
 * Stitches and reframes in one go: for every pixel of the finished picture it works out which way that pixel looks,
 * where that lands in each lens, and blends the two near the join. No full 360 picture is ever made, which is why
 * it's quick. Follows View.look and Lens.land exactly.
 */
object Shader {
    const val VERTEX = """#version 300 es
out vec2 at;
void main() {
  vec2 c = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
  at = c;
  gl_Position = vec4(c * 2.0 - 1.0, 0.0, 1.0);
}"""

    /** [external] is false only in tests, which feed it ordinary pictures. */
    fun fragment(external: Boolean = true) = "#version 300 es\n" +
        (if (external) "#extension GL_OES_EGL_image_external_essl3 : require\n#define PIC samplerExternalOES\n" else "#define PIC sampler2D\n") + BODY

    private const val BODY = """precision highp float;
precision highp PIC;
in vec2 at;
out vec4 colour;
uniform PIC pic0, pic1;
uniform mat4 fix0, fix1;      // how the decoder laid out its picture
uniform bool shared0;         // both lenses side by side in one picture
uniform mat3 toCamera;        // the picture's frame to the camera's
uniform mat3 toLens[2];
uniform vec4 poly[2];         // all zero when the lens uses the sphere model
uniform vec4 sphere[2];       // xi, focal x, focal y
uniform vec3 radial[2];
uniform vec2 tangent[2];
uniform vec4 frame[2];        // centre x and y, then 1 / (width - 1) and 1 / (height - 1)
uniform vec2 scale;
uniform float back;
uniform float parallax;       // half the gap between the lenses over how far away things are
uniform float feather;        // half the width of the blend, in radians
uniform vec3 gain[2];
uniform int fine;             // samples each way, for tiny planets
uniform vec2 size;
uniform bool ring;            // draw the join as each lens sees it, to match their colours

vec3 look(vec2 p) {
  vec3 ray = normalize(vec3(1.0, -(2.0 * p.x - 1.0) * scale.x, (2.0 * p.y - 1.0) * scale.y));
  float a = back * ray.x;
  float r = a + sqrt(max(a * a - back * back + 1.0, 0.0));
  return toCamera * vec3(r * ray.x - back, r * ray.yz);
}

vec2 land(int i, vec3 d) {
  vec2 p;
  if (sphere[i].y == 0.0) {
    float s = length(d.xy);
    float t = atan(s, d.z);
    float r = t * (poly[i].x + t * (poly[i].y + t * (poly[i].z + t * poly[i].w)));
    p = s < 1e-6 ? vec2(0.0) : d.xy / s * r;
  } else {
    vec2 q = d.xy / (d.z + sphere[i].x);
    float r2 = dot(q, q);
    float k = 1.0 + r2 * (radial[i].x + r2 * (radial[i].y + r2 * radial[i].z));
    vec2 t = tangent[i];
    p = q * k + vec2(2.0 * t.x * q.x * q.y + t.y * (r2 + 2.0 * q.x * q.x), t.x * (r2 + 2.0 * q.y * q.y) + 2.0 * t.y * q.x * q.y);
    p *= sphere[i].yz;
  }
  return (p + frame[i].xy) * frame[i].zw;
}

vec3 read(int i, vec2 p) {
  p = clamp(p, 0.001, 0.999);
  if (shared0) p.x = (p.x + float(i)) * 0.5;
  vec4 q = vec4(p.x, 1.0 - p.y, 0.0, 1.0);
  vec3 c = (i == 0 || shared0) ? texture(pic0, (fix0 * q).xy).rgb : texture(pic1, (fix1 * q).xy).rgb;
  return c * gain[i];
}

vec3 seen(vec3 d) {
  vec3 sum = vec3(0.0); float total = 0.0;
  for (int i = 0; i < 2; i++) {
    vec3 v = normalize(toLens[i] * (d - vec3(0.0, 0.0, i == 0 ? parallax : -parallax)));
    float edge = 1.5707963 + feather - acos(clamp(v.z, -1.0, 1.0));
    if (edge <= 0.0) continue;
    float w = smoothstep(0.0, 1.0, edge / (2.0 * feather));
    sum += w * read(i, land(i, v)); total += w;
  }
  return total > 0.0 ? sum / total : vec3(0.0);
}

void main() {
  if (ring) {
    int i = int(gl_FragCoord.y);
    float a = gl_FragCoord.x / size.x * 6.2831853;
    colour = vec4(read(i, land(i, toLens[i] * vec3(cos(a), sin(a), 0.0))), 1.0);
    return;
  }
  vec3 sum = vec3(0.0);
  for (int y = 0; y < fine; y++) for (int x = 0; x < fine; x++)
    sum += seen(look(at + ((vec2(float(x), float(y)) + 0.5) / float(fine) - 0.5) / size));
  colour = vec4(sum / float(fine * fine), 1.0);
}"""
}
