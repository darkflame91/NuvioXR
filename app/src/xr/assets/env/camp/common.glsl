// Camp: put in front of every fragment shader of the scene. EnvDither (env_gl.cpp) hides the 8-bit steps of dark gradients.
vec4 finish(highp vec3 c) { return vec4(max(EnvDither(c), vec3(0.0)), 1.0); }
