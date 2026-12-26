// In WebRTC's package, though it is this app's own: the drawer that takes a shader of one's
// choosing (GlGenericDrawer) is open to that package alone.
package org.webrtc

import android.opengl.GLES20

/**
 * Draws a video frame either flat, as any picture is drawn, or, when [around] is set, as a person
 * looking around inside a whole 360 picture sees it: the same view the web page draws for the
 * people watching (see FRAGMENT in viewer/index.html, which this follows).
 */
class LookDrawer : RendererCommon.GlDrawer {
    @Volatile var around = false

    // Where the view should point, in radians; what is drawn glides there unless told to jump.
    @Volatile private var wantedYaw = 0f
    @Volatile private var wantedPitch = 0f
    @Volatile private var jump = true
    private var shownYaw = 0f
    private var shownPitch = 0f

    fun look(yaw: Float, pitch: Float, atOnce: Boolean) {
        wantedYaw = yaw
        wantedPitch = pitch
        if (atOnce) jump = true
    }

    private val flat = GlRectDrawer()
    private var yawAt = 0
    private var pitchAt = 0
    private var tanAt = 0
    private var aspectAt = 0
    private val turned = GlGenericDrawer(VERTEX, FRAGMENT, object : GlGenericDrawer.ShaderCallbacks {
        override fun onNewShader(shader: GlShader) {
            yawAt = shader.getUniformLocation("yaw")
            pitchAt = shader.getUniformLocation("pitch")
            tanAt = shader.getUniformLocation("tanHalfFov")
            aspectAt = shader.getUniformLocation("aspect")
        }

        override fun onPrepareShader(shader: GlShader, texMatrix: FloatArray, frameWidth: Int, frameHeight: Int, viewportWidth: Int, viewportHeight: Int) {
            if (jump) {
                jump = false
                shownYaw = wantedYaw
                shownPitch = wantedPitch
            } else {
                // The short way round, a part of the way each frame.
                var turn = (wantedYaw - shownYaw) % TWO_PI
                if (turn > Math.PI) turn -= TWO_PI else if (turn < -Math.PI) turn += TWO_PI
                shownYaw += turn * 0.2f
                shownPitch += (wantedPitch - shownPitch) * 0.2f
            }
            GLES20.glUniform1f(yawAt, shownYaw)
            GLES20.glUniform1f(pitchAt, shownPitch)
            GLES20.glUniform1f(tanAt, 1f) // 90 degrees from top to bottom, as viewers start with
            GLES20.glUniform1f(aspectAt, viewportWidth.toFloat() / viewportHeight.coerceAtLeast(1))
        }
    })

    private fun drawer(): RendererCommon.GlDrawer = if (around) turned else flat

    override fun drawOes(oesTextureId: Int, texMatrix: FloatArray, frameWidth: Int, frameHeight: Int, viewportX: Int, viewportY: Int, viewportWidth: Int, viewportHeight: Int) =
        drawer().drawOes(oesTextureId, texMatrix, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight)

    override fun drawRgb(textureId: Int, texMatrix: FloatArray, frameWidth: Int, frameHeight: Int, viewportX: Int, viewportY: Int, viewportWidth: Int, viewportHeight: Int) =
        drawer().drawRgb(textureId, texMatrix, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight)

    override fun drawYuv(yuvTextures: IntArray, texMatrix: FloatArray, frameWidth: Int, frameHeight: Int, viewportX: Int, viewportY: Int, viewportWidth: Int, viewportHeight: Int) =
        drawer().drawYuv(yuvTextures, texMatrix, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight)

    override fun release() {
        flat.release()
        turned.release()
    }

    private companion object {
        const val TWO_PI = (2 * Math.PI).toFloat()

        // Hands the fragment shader the spot on the screen. It is worked out from in_tc (0 to 1
        // across the view) because WebRTC's drawer insists on finding that attribute in use: a
        // phone's shader compiler drops an attribute that nothing reads, and the drawer then throws.
        const val VERTEX = """
varying highp vec2 ndc;
attribute vec4 in_pos;
attribute vec4 in_tc;
void main() {
  gl_Position = in_pos;
  ndc = in_tc.xy * 2.0 - 1.0;
}
"""

        // (WebRTC turns "sample(" into a read of whichever kind of texture the frame is.)
        const val FRAGMENT = """
varying highp vec2 ndc;
uniform highp mat4 tex_mat;
uniform highp float yaw;
uniform highp float pitch;
uniform highp float tanHalfFov;
uniform highp float aspect;
void main() {
  highp vec3 d = normalize(vec3(ndc.x * aspect * tanHalfFov, ndc.y * tanHalfFov, -1.0));
  highp float cp = cos(pitch);
  highp float sp = sin(pitch);
  d = vec3(d.x, d.y * cp - d.z * sp, d.y * sp + d.z * cp);
  highp float cy = cos(yaw);
  highp float sy = sin(yaw);
  d = vec3(d.x * cy - d.z * sy, d.y, d.x * sy + d.z * cy);
  highp float lon = atan(d.x, -d.z);
  highp float lat = asin(clamp(d.y, -1.0, 1.0));
  highp vec2 spot = vec2(lon / 6.283185307179586 + 0.5, 0.5 + lat / 3.141592653589793);
  gl_FragColor = sample((tex_mat * vec4(spot, 0.0, 1.0)).xy);
}
"""
    }
}
