#version 300 es
// Kopie aus bcc-platform/web/apps/nas/src/photos/editor/shaders/edit.vert.glsl - dort ändern und mit tools/port-editor.py übernehmen.
// BCC editor: one full-screen triangle. Same file on the website (WebGL2) and in the Gallerie app (GLES 3.0).
void main() {
  vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
  gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}
