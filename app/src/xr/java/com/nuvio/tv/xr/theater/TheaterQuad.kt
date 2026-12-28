package com.nuvio.tv.xr.theater

/**
 * Every quad of the theater scene, in one place. `XrImmersiveSession.setQuad` replaces the quad with the same id, so an
 * id used twice makes one of the two vanish without an error. Add new quads here ([TheaterQuadTest] checks ids and
 * order); [z] is the compositor order, higher = on top.
 */
internal enum class TheaterQuad(val id: Int, val z: Int) {
    SCREEN(id = 100, z = 0),
    SUBTITLES(id = 104, z = 10),
    CONTROLS(id = 101, z = 20),
    /** Device stats: over the controls and the menu, under the laser. */
    STATS(id = 105, z = 25),
    /** Short messages ([TheaterNotice]). */
    NOTICE(id = 106, z = 26),
    LASER(id = 102, z = 30),
    CURSOR(id = 103, z = 31),
    ;

    companion object {
        /** Order of [SCREEN] while the film plays in the small window of the recommendation page. */
        const val FILM_WINDOW_Z = 21
    }
}
