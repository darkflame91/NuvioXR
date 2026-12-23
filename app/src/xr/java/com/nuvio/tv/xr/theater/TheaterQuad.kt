package com.nuvio.tv.xr.theater

/**
 * HF16: every quad of the theater scene, in one place. `XrImmersiveSession.setQuad` replaces the quad with the same id,
 * so an id used twice makes one of the two vanish without an error: until HF16 the laser and the subtitles were both
 * 102, and theater subtitles never showed while a controller was in use. Add new quads here ([TheaterQuadTest] checks
 * ids and order); [z] is the compositor order, higher = on top.
 */
internal enum class TheaterQuad(val id: Int, val z: Int) {
    SCREEN(id = 100, z = 0),
    SUBTITLES(id = 104, z = 10),
    CONTROLS(id = 101, z = 20),
    /** HF20 device stats: over the controls and the menu, under the laser. */
    STATS(id = 105, z = 25),
    /** HF17 short messages ([TheaterNotice]). */
    NOTICE(id = 106, z = 26),
    LASER(id = 102, z = 30),
    CURSOR(id = 103, z = 31),
    ;

    companion object {
        /** P2.11: order of [SCREEN] while the film plays in the small window of the recommendation page. */
        const val FILM_WINDOW_Z = 21
    }
}
