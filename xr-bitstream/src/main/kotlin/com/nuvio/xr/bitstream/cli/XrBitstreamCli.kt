package com.nuvio.xr.bitstream.cli

import com.nuvio.xr.bitstream.BitstreamException
import com.nuvio.xr.bitstream.NalFraming
import com.nuvio.xr.bitstream.ParseResult
import com.nuvio.xr.bitstream.hevc.HevcAccessUnits
import com.nuvio.xr.bitstream.hevc.HevcConfigRecord
import com.nuvio.xr.bitstream.hevc.MvHevcRewriter
import java.io.BufferedOutputStream
import java.io.File
import kotlin.system.exitProcess

private const val USAGE = """usage: xr-bitstream mvhevc [--fps <rate>] [--no-copies] [--info] <input.mov|.mp4|.hevc> [<output.hevc>]

Rewrites a two-view MV-HEVC stream (MP4 / MOV hvc1 + lhvC track, or an Annex B elementary stream) into a
single-layer HEVC Annex B stream at twice the output picture rate: base view at POC 4k, a non-output copy of it
(the long-term inter-layer reference) at 4k + 1, second view at 4k + 2.
--fps        content frame rate, for the output level (default: from the MP4 track; Annex B: twice the input level's rate)
--no-copies  no copy pictures: base 2k, second view 2k + 1 (inexact second view, see ARCHITECTURE-bitstream.md B4)
--info       rewrite in memory and print the report only

Exit status: 0 rewritten, 2 unsupported stream (play the base view in 2D), 3 malformed stream, 1 usage or I/O error."""

/** CLI harness for the bitstream rewriters (P4.1); see notes:ARCHITECTURE-bitstream and xr-scripts/mvhevc-verify.sh. */
fun main(args: Array<String>) {
    exitProcess(XrBitstreamCli.run(args.toList()))
}

object XrBitstreamCli {
    fun run(args: List<String>): Int {
        if (args.firstOrNull() != "mvhevc") return usage()
        var fps: Double? = null
        var info = false
        var copies = true
        val files = ArrayList<String>()
        var i = 1
        while (i < args.size) {
            when (val a = args[i]) {
                "--fps" -> fps = args.getOrNull(++i)?.toDoubleOrNull() ?: return usage()
                "--info" -> info = true
                "--no-copies" -> copies = false
                else -> if (a.startsWith("--")) return usage() else files += a
            }
            i++
        }
        if (files.size != (if (info) 1 else 2) && !(info && files.size == 2)) return usage()
        return try {
            mvhevc(File(files[0]), files.getOrNull(1)?.takeIf { !info }?.let(::File), fps, copies)
        } catch (e: BitstreamException) {
            System.err.println("MALFORMED: ${e.message}")
            3
        } catch (e: java.io.IOException) {
            System.err.println("I/O error: ${e.message}")
            1
        }
    }

    private fun usage(): Int {
        System.err.println(USAGE)
        return 1
    }

    private fun mvhevc(input: File, output: File?, fpsOption: Double?, copies: Boolean): Int {
        val annexB = input.extension.lowercase() in setOf("hevc", "h265", "265", "bin")
        val accessUnits: List<List<ByteArray>>
        var config: List<ByteArray> = emptyList()
        var fps = fpsOption
        if (annexB) {
            accessUnits = HevcAccessUnits.split(NalFraming.splitAnnexB(input.readBytes()))
        } else {
            val t = IsoBmffHevcTrack.read(input)
            val rec = HevcConfigRecord.parse(t.hvcC, false).getOrThrow()
            val lrec = t.lhvC?.let { HevcConfigRecord.parse(it, true).getOrThrow() }
            config = rec.nalUnits + (lrec?.nalUnits ?: emptyList())
            accessUnits = t.samples.map { NalFraming.splitLengthPrefixed(it, rec.nalLengthSize) }
            if (fps == null) fps = t.frameRate
        }
        val rw = MvHevcRewriter(MvHevcRewriter.Options(frameRate = fps, interLayerCopies = copies))
        val sink = output?.let { BufferedOutputStream(it.outputStream(), 1 shl 20) }
        var result: ParseResult<*> = rw.acceptParameterSets(config)
        var written = 0
        try {
            if (result is ParseResult.Ok) for ((n, au) in accessUnits.withIndex()) {
                result = rw.rewrite(au)
                val r = result
                if (r !is ParseResult.Ok) {
                    System.err.println("stopped at access unit $n of ${accessUnits.size}")
                    break
                }
                @Suppress("UNCHECKED_CAST")
                for (outAu in r.value as List<List<ByteArray>>) {
                    if (sink != null) sink.write(NalFraming.joinAnnexB(outAu))
                    written++
                }
            }
        } finally {
            sink?.close()
        }
        println("input: $input (${if (annexB) "Annex B" else "ISO BMFF"}, ${accessUnits.size} access units${fps?.let { ", %.3f fps".format(it) } ?: ""})")
        rw.views?.let { v ->
            val eye = when (v.baseIsLeft) { true -> "base = left eye"; false -> "base = right eye"; null -> "eyes not signalled in the bitstream" }
            println("views: base layer ${v.baseLayerId} (view id ${v.baseViewId}), second layer ${v.secondLayerId} (view id ${v.secondViewId}); $eye")
        }
        rw.outputSets?.let { o ->
            println("level: ${o.inputLevelIdc} -> ${o.sps.profileTierLevel?.generalLevelIdc}; dpb ${o.sps.maxDecPicBufferingMinus1.map { it + 1 }} reorder ${o.sps.maxNumReorderPics} latency+1 ${o.sps.maxLatencyIncreasePlus1}; POC LSB bits ${o.sps.log2MaxPicOrderCntLsb}")
        }
        println("stats: ${rw.stats}")
        println("output: ${output ?: "(none)"}, $written access units")
        return when (val r = result) {
            is ParseResult.Ok -> { println("OK"); 0 }
            is ParseResult.Unsupported -> { println("UNSUPPORTED: ${r.reason}"); 2 }
            is ParseResult.Malformed -> { println("MALFORMED: ${r.reason}"); 3 }
        }
    }
}
