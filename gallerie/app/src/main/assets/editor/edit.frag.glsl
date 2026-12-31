#version 300 es
// Kopie aus bcc-platform/web/apps/nas/src/photos/editor/shaders/edit.frag.glsl - dort ändern und mit tools/port-editor.py übernehmen.
// BCC editor: renders one recipe. Same file on the website (WebGL2) and in the Gallerie app (GLES 3.0).
// The numbers come from recipe.ts / Recipe.kt (geometry, toneLut, colorMatrix, effects).
precision highp float;

uniform sampler2D uSrc;     // stored picture (not turned by EXIF), first row at v = 0
uniform sampler2D uLut;     // 256 x 1, red channel = tone curve
uniform mat3 uM;            // output (u,v,1) -> stored (u,v) (projective)
uniform mat4 uColor;        // colour matrix ...
uniform vec4 uColorOff;     // ... and its offsets
uniform vec4 uFx;           // shadows, highlights, pop, vignette   (-1..1)
uniform vec4 uFx2;          // sharpen, denoise (0..1), skin, blue (-1..1)
uniform vec2 uTexel;        // 1 / stored size
uniform vec4 uTile;         // x, y of this tile in output pixels, output width, height
uniform float uTileH;       // tile height in pixels (gl_FragCoord counts from the bottom)

out vec4 outColor;

const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);

vec3 src(vec2 uv) { return texture(uSrc, uv).rgb; }
float lut(float x) { return texture(uLut, vec2((clamp(x, 0.0, 1.0) * 255.0 + 0.5) / 256.0, 0.5)).r; }

vec3 rgb2hsv(vec3 c) {
  vec4 K = vec4(0.0, -1.0 / 3.0, 2.0 / 3.0, -1.0);
  vec4 p = mix(vec4(c.bg, K.wz), vec4(c.gb, K.xy), step(c.b, c.g));
  vec4 q = mix(vec4(p.xyw, c.r), vec4(c.r, p.yzx), step(p.x, c.r));
  float d = q.x - min(q.w, q.y);
  return vec3(abs(q.z + (q.w - q.y) / (6.0 * d + 1e-10)), d / (q.x + 1e-10), q.x);
}
vec3 hsv2rgb(vec3 c) {
  vec3 p = abs(fract(c.xxx + vec3(1.0, 2.0 / 3.0, 1.0 / 3.0)) * 6.0 - 3.0);
  return c.z * mix(vec3(1.0), clamp(p - 1.0, 0.0, 1.0), c.y);
}
float hueNear(float h, float centre, float width) {
  float d = abs(h - centre); d = min(d, 1.0 - d);
  return exp(-(d * d) / (width * width));
}

void main() {
  vec2 o = vec2(uTile.x + gl_FragCoord.x, uTile.y + (uTileH - gl_FragCoord.y)) / uTile.zw;   // output (u,v), top-left 0
  vec3 p = uM * vec3(o, 1.0);
  vec2 uv = p.xy / p.z;
  if (uv.x < -0.001 || uv.y < -0.001 || uv.x > 1.001 || uv.y > 1.001) { outColor = vec4(0.0, 0.0, 0.0, 1.0); return; }
  vec3 c = src(uv);

  // denoise: edge-preserving 3x3 average
  float dn = uFx2.y;
  if (dn > 0.0) {
    vec3 acc = c; float wsum = 1.0;
    for (int y = -1; y <= 1; y++) for (int x = -1; x <= 1; x++) {
      if (x == 0 && y == 0) continue;
      vec3 n = src(uv + vec2(float(x), float(y)) * uTexel * 1.5);
      float w = exp(-dot(n - c, n - c) / (0.002 + 0.02 * dn));
      acc += n * w; wsum += w;
    }
    c = mix(c, acc / wsum, dn);
  }
  // sharpen: unsharp mask with a small cross
  if (uFx2.x > 0.0) {
    vec3 blur = (src(uv + vec2(uTexel.x, 0.0)) + src(uv - vec2(uTexel.x, 0.0)) + src(uv + vec2(0.0, uTexel.y)) + src(uv - vec2(0.0, uTexel.y))) * 0.25;
    c += (c - blur) * uFx2.x * 1.5;
  }
  // pop: local contrast against a wide ring average (about 1.5 % of the picture)
  if (uFx.z != 0.0) {
    float local = 0.0;
    for (int k = 0; k < 12; k++) {
      float a = float(k) * 0.5235988;
      local += dot(src(uv + vec2(cos(a), sin(a)) * 0.015), LUMA);
    }
    local /= 12.0;
    float l = dot(c, LUMA);
    c += (l - local) * uFx.z * (uFx.z > 0.0 ? 0.6 : 0.4);
    c = mix(vec3(dot(c, LUMA)), c, 1.0 + uFx.z * 0.2);
  }
  c = clamp(c, 0.0, 1.0);

  // tone curve (black/white point, brightness, contrast)
  c = vec3(lut(c.r), lut(c.g), lut(c.b));

  // shadows / highlights on luminance masks
  float L = dot(c, LUMA);
  float d = uFx.x * 0.45 * (1.0 - smoothstep(0.0, 0.55, L)) + uFx.y * 0.45 * smoothstep(0.45, 1.0, L);
  c = d > 0.0 ? c + d * (1.0 - c) : c + d * c;

  // colour matrix (saturation, warmth, tint, filter)
  c = clamp((uColor * vec4(c, 1.0)).rgb + uColorOff.rgb, 0.0, 1.0);

  // skin and blue tones: hue-selective
  if (uFx2.z != 0.0 || uFx2.w != 0.0) {
    vec3 h = rgb2hsv(c);
    float skin = hueNear(h.x, 0.07, 0.05) * smoothstep(0.1, 0.3, h.y);
    h.x = fract(h.x - uFx2.z * 0.03 * skin);
    h.y = clamp(h.y * (1.0 + uFx2.z * 0.25 * skin), 0.0, 1.0);
    float blue = hueNear(h.x, 0.6, 0.08) * smoothstep(0.05, 0.25, h.y);
    h.y = clamp(h.y * (1.0 + uFx2.w * 0.6 * blue), 0.0, 1.0);
    c = hsv2rgb(h);
  }

  // vignette (positive darkens the edges, negative lightens them)
  if (uFx.w != 0.0) {
    vec2 q = (o - 0.5) * vec2(uTile.z / max(uTile.z, uTile.w), uTile.w / max(uTile.z, uTile.w)) * 2.0;
    float v = smoothstep(0.35, 1.25, length(q));
    c = uFx.w > 0.0 ? c * (1.0 - uFx.w * 0.65 * v) : c + (-uFx.w) * 0.45 * v * (1.0 - c);
  }
  outColor = vec4(clamp(c, 0.0, 1.0), 1.0);
}
