package com.nuvio.tv.xr.mvstereo

import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.ExtractorInput

/**
 * The forked Media3 MP4 parser (`BoxParser.parseVideoSampleEntry`) rejects an MV-HEVC track (VPS with two or more
 * layers) whose `vexu/eyes/stri` box does not flag both the left and the right eye view
 * ("both eye views must be marked as available", `ERROR_CODE_PARSING_CONTAINER_MALFORMED`), and also one with
 * `eye_views_reversed` set ("for MV-HEVC, eye_views_reversed must be set to false"). Some encoders write such `stri`
 * boxes although the file is a normal two-layer MV-HEVC file. The check cannot be turned off, so the sample-entry bytes
 * are patched on their way into the parser: the left/right bits are set and the reversed bit is cleared. The stream then
 * plays (base view in 2D; both layers for the theater's MV stereo path). That the bit was set (the base view is the
 * right eye) is reported to the caller, so the MV path keeps its meaning ([MvStereoInfo.resolveBaseIsLeft]).
 */
internal object MvHevcStriPatch {
    private const val STRI_BOX_SIZE = 13
    private const val MAX_SCANNED_BYTES = 1 shl 20
    private const val BOTH_EYES = 0x03
    private const val REVERSED = 0x08

    /**
     * Fixes every `stri` box found in `data[offset, offset + length)` in place; [onReversed] is called for each box that
     * had `eye_views_reversed` set. Returns the number of boxes changed.
     */
    fun patch(data: ByteArray, offset: Int, length: Int, onReversed: () -> Unit = {}): Int {
        if (length < STRI_BOX_SIZE || length > MAX_SCANNED_BYTES) return 0
        var changed = 0
        val last = offset + length - STRI_BOX_SIZE
        var i = offset
        while (i <= last) {
            // size 13 | 'stri' | version/flags 0 | 1 flag byte
            if (data[i + 3].toInt() == STRI_BOX_SIZE && data[i].toInt() == 0 && data[i + 1].toInt() == 0 &&
                data[i + 2].toInt() == 0 && data[i + 4] == 's'.code.toByte() && data[i + 5] == 't'.code.toByte() &&
                data[i + 6] == 'r'.code.toByte() && data[i + 7] == 'i'.code.toByte() &&
                data[i + 8].toInt() == 0 && data[i + 9].toInt() == 0 && data[i + 10].toInt() == 0 &&
                data[i + 11].toInt() == 0
            ) {
                val flags = data[i + 12].toInt() and 0xFF
                if (flags and REVERSED != 0) onReversed()
                val fixed = (flags or BOTH_EYES) and REVERSED.inv()
                if (fixed != flags) {
                    data[i + 12] = fixed.toByte()
                    changed++
                }
                i += STRI_BOX_SIZE
            } else {
                i++
            }
        }
        return changed
    }
}

/**
 * Forwards to [delegate]; `readFully` results go through [MvHevcStriPatch] (the MP4 parsers read sample entries with
 * `readFully`) and to [onRead] (HF23).
 */
@UnstableApi
internal class StriPatchingExtractorInput(
    private val delegate: ExtractorInput,
    private val onRead: (ByteArray, Int, Int) -> Unit = { _, _, _ -> },
    private val onReversed: () -> Unit = {},
) : ExtractorInput by delegate {
    val wrapped: ExtractorInput get() = delegate

    override fun readFully(target: ByteArray, offset: Int, length: Int) {
        delegate.readFully(target, offset, length)
        MvHevcStriPatch.patch(target, offset, length, onReversed)
        onRead(target, offset, length)
    }

    override fun readFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean {
        val ok = delegate.readFully(target, offset, length, allowEndOfInput)
        if (ok) {
            MvHevcStriPatch.patch(target, offset, length, onReversed)
            onRead(target, offset, length)
        }
        return ok
    }
}
