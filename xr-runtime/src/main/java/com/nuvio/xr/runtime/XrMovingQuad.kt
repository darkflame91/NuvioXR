package com.nuvio.xr.runtime

import com.nuvio.xr.runtime.input.PointerLook

/**
 * P2.12: a small SOLID layer that moves every frame (the pointer's beam or cursor) without making objects: [quad] says what
 * it is, [show] only where and how. Render thread, except [remove].
 */
class XrMovingQuad(private val session: XrImmersiveSession, private val quad: XrQuad) {
    private val params = quad.nativeParams()
    /** True at first, so the first [show] also hides what an earlier owner of the id left. */
    private var shown = true

    fun show(sprite: PointerLook.Sprite) {
        if (!sprite.visible) {
            if (shown) session.setMovingQuad(quad, visible = false, params)
            shown = false
            return
        }
        shown = true
        sprite.pose.copyInto(params)
        params[WIDTH] = sprite.width
        params[HEIGHT] = sprite.height
        params[RED] = sprite.red
        params[GREEN] = sprite.green
        params[BLUE] = sprite.blue
        params[ALPHA] = sprite.alpha
        params[ACTIVE] = sprite.active
        params[PRESSED] = sprite.pressed
        session.setMovingQuad(quad, visible = true, params)
    }

    fun remove() = session.removeQuad(quad.id)

    /** Places in [XrQuad.nativeParams]. */
    internal companion object {
        const val WIDTH = 7
        const val HEIGHT = 8
        const val RED = 9
        const val GREEN = 10
        const val BLUE = 11
        const val ALPHA = 12
        const val SHAPE = 52
        const val ACTIVE = 53
        const val PRESSED = 54
    }
}
