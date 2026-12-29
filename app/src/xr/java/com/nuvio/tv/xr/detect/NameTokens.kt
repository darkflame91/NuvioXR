package com.nuvio.tv.xr.detect

/**
 * Token table for filenames, addon stream names/descriptions and titles.
 *
 * Names are split into whole words on every non-alphanumeric character (`Movie.2024.3D.Half-SBS` → `MOVIE 2024 3D HALF
 * SBS`), so a token never matches inside another word (`SBSX`, `EAC3`, `360P`, `TABLE`). Multi-word tokens (`HALF SBS`,
 * `H OU`, `VR 180`, `FISHEYE 190`) are matched longest first.
 *
 * Strong tokens are unambiguous. Weak tokens are common words or numbers (`SBS` is also a Korean TV network, `OU`
 * French "or", `360` a file size): they only count when the same name has another stereo/VR token, or when the frame
 * aspect supports them. `3D` alone says "stereo" but not which layout.
 */
internal object NameTokens {

    enum class Family { SBS, TB }

    /** Generic equirect: degrees taken from a `180`/`360` token in the same name, else 360. */
    val ERP_GENERIC: Projection? = null

    data class Hit(
        val label: String,
        val strong: Boolean,
        val family: Family? = null,
        val half: Boolean? = null,
        val eye: EyeOrder? = null,
        val projection: Projection? = null,
        /** 2 = specific projection (fisheye, EAC, cubemap, HEQ), 1 = VR180/VR360, 0 = bare 180/360. */
        val projectionRank: Int = -1,
        val isEquirectWord: Boolean = false,
        /** `3D` / `3-D`: stereo without a layout. */
        val is3d: Boolean = false,
        /** The file alternates left and right frames. */
        val isFrameSequential: Boolean = false,
        /** `VR`: context only. */
        val isVr: Boolean = false,
    )

    private class Rule(val seq: List<String>, val hit: Hit)

    private val rules: List<Rule> = buildList {
        fun add(hit: Hit, vararg forms: String) = forms.forEach { add(Rule(it.split(' '), hit)) }
        // Frame-packed layouts, strong.
        add(Hit("HSBS", true, Family.SBS, half = true), "HSBS", "HALFSBS", "HALF SBS", "H SBS", "HALF SIDE BY SIDE")
        add(Hit("FSBS", true, Family.SBS, half = false), "FSBS", "FULLSBS", "FULL SBS", "F SBS", "FULL SIDE BY SIDE")
        // DeoVR "_3dh" / "_3dv": horizontal (SBS) / vertical (TB) stereo, no half/full meaning.
        add(Hit("3DSBS", true, Family.SBS), "3DSBS", "3DH")
        add(Hit("3DTB", true, Family.TB), "3DTB", "3DOU", "3DV")
        add(Hit("HOU", true, Family.TB, half = true),
            "HOU", "HALFOU", "HALF OU", "H OU", "HTB", "HALFTB", "HALF TB", "H TB", "HTAB", "HALF TAB", "H TAB",
            "HALF OVER UNDER", "HALF TOP BOTTOM", "HALF TOP AND BOTTOM")
        add(Hit("FOU", true, Family.TB, half = false),
            "FULLOU", "FULL OU", "F OU", "FTB", "FULLTB", "FULL TB", "F TB", "FTAB", "FULL TAB", "F TAB",
            "FULL OVER UNDER", "FULL TOP BOTTOM", "FULL TOP AND BOTTOM")
        // Frame-packed layouts, weak.
        add(Hit("SBS", false, Family.SBS), "SBS", "SIDE BY SIDE")
        add(Hit("LR", false, Family.SBS, eye = EyeOrder.LEFT_FIRST), "LR")
        add(Hit("RL", false, Family.SBS, eye = EyeOrder.RIGHT_FIRST), "RL")
        add(Hit("TB", false, Family.TB), "TB", "TAB", "OU", "TOP BOTTOM", "TOP AND BOTTOM", "OVER UNDER", "ABOVE BELOW")
        // Context.
        add(Hit("3D", false, is3d = true), "3D", "3 D")
        add(Hit("FRAMESEQ", true, is3d = true, isFrameSequential = true),
            "FRAME SEQUENTIAL", "FRAMESEQUENTIAL", "FRAME SEQ", "FRAMESEQ", "FRAME ALTERNATE", "ALTERNATE FRAME", "ALTERNATE FRAMES")
        add(Hit("VR", false, isVr = true), "VR")
        // Projections, strong.
        add(Hit("VR180", true, projection = Projection.ERP_180, projectionRank = 1),
            "VR180", "180VR", "VR 180", "180 VR", "180X180", "180 X 180")
        add(Hit("VR360", true, projection = Projection.ERP_360, projectionRank = 1),
            "VR360", "360VR", "VR 360", "360 VR", "360X180", "360 X 180")
        add(Hit("EQUIRECT", true, projection = ERP_GENERIC, projectionRank = 1, isEquirectWord = true),
            "EQUIRECT", "EQUIRECTANGULAR", "ERP")
        add(Hit("HEQ", true, projection = Projection.HEQ_180, projectionRank = 2), "HEQ", "HEQ180", "HEQ 180")
        add(Hit("CUBEMAP", true, projection = Projection.CUBEMAP_3X2, projectionRank = 2),
            "CUBEMAP", "CUBEMAP 3X2", "CUBEMAP3X2", "C3X2")
        add(Hit("CUBEMAP6X1", true, projection = Projection.CUBEMAP_6X1, projectionRank = 2),
            "CUBEMAP 6X1", "CUBEMAP6X1", "C6X1")
        add(Hit("EAC", true, projection = Projection.EAC, projectionRank = 2), "EAC", "EAC360")
        add(Hit("FISHEYE", true, projection = Projection.FISHEYE_180, projectionRank = 2),
            "FISHEYE", "FISH EYE", "FISHEYE180", "FISHEYE 180", "F180")
        add(Hit("FISHEYE190", true, projection = Projection.FISHEYE_190, projectionRank = 2),
            "FISHEYE190", "FISHEYE 190", "F190", "RF52")
        add(Hit("FISHEYE200", true, projection = Projection.FISHEYE_200, projectionRank = 2),
            "FISHEYE200", "FISHEYE 200", "F200", "MKX200")
        add(Hit("FISHEYE220", true, projection = Projection.FISHEYE_220, projectionRank = 2),
            "FISHEYE220", "FISHEYE 220", "F220", "MKX220", "VRCA220")
        // Projections, weak (bare numbers).
        add(Hit("180", false, projection = Projection.ERP_180, projectionRank = 0), "180")
        add(Hit("360", false, projection = Projection.ERP_360, projectionRank = 0), "360")
    }.sortedByDescending { it.seq.size }

    /** Units after a number token: `360 MB`, `180 MIN` are not projections. */
    private val unitWords = setOf(
        "MB", "GB", "KB", "TB", "MIB", "GIB", "KIB", "KBPS", "MBPS", "FPS", "HZ", "MIN", "MINS", "MINUTES", "SEC", "S", "P", "PX", "K",
    )

    fun tokenize(text: String): List<String> =
        text.uppercase().split(Regex("[^A-Z0-9]+")).filter { it.isNotEmpty() }

    fun scan(text: String): List<Hit> {
        val tokens = tokenize(text)
        val hits = ArrayList<Hit>()
        var i = 0
        while (i < tokens.size) {
            val rule = rules.firstOrNull { matches(tokens, i, it) }
            if (rule == null) {
                i++
                continue
            }
            hits += rule.hit
            i += rule.seq.size
        }
        return hits
    }

    private fun matches(tokens: List<String>, at: Int, rule: Rule): Boolean {
        if (at + rule.seq.size > tokens.size) return false
        for (k in rule.seq.indices) if (tokens[at + k] != rule.seq[k]) return false
        val next = tokens.getOrNull(at + rule.seq.size)
        val prev = tokens.getOrNull(at - 1)
        return when (rule.hit.label) {
            // "EAC-3" / "EAC 3" is the audio codec E-AC-3.
            "EAC" -> next != "3"
            // "360 MB", "180 min", "640x360".
            "180", "360" -> next !in unitWords && prev != "X"
            // "1.2 TB" is a size.
            "TB" -> !(rule.seq == listOf("TB") && prev != null && prev.all { it.isDigit() })
            else -> true
        }
    }
}
