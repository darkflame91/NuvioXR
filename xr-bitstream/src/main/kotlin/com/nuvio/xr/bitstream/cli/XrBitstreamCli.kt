package com.nuvio.xr.bitstream.cli

import com.nuvio.xr.bitstream.BitstreamException
import com.nuvio.xr.bitstream.NalFraming
import com.nuvio.xr.bitstream.ParseResult
import com.nuvio.xr.bitstream.h264.H264AccessUnits
import com.nuvio.xr.bitstream.h264.MvcRewriter
import com.nuvio.xr.bitstream.hevc.HevcAccessUnits
import com.nuvio.xr.bitstream.hevc.HevcConfigRecord
import com.nuvio.xr.bitstream.hevc.MvHevcRewriter
import java.io.BufferedOutputStream
import java.io.File
import kotlin.system.exitProcess

private const val USAGE = """usage: xr-bitstream mvhevc [--fps <rate>] [--no-copies] [--info] <input.mov|.mp4|.hevc> [<output.hevc>]
       xr-bitstream mvc [--fps <rate>] [--dep <dependent.h264>] [--input-out <mvc.264>] [--start-au <n>] [--info] <input.264|.m2ts|.mts|.ssif> [<output.264>]

Rewrites a two-view MV-HEVC stream (MP4 / MOV hvc1 + lhvC track, or an Annex B elementary stream) into a
single-layer HEVC Annex B stream at twice the output picture rate: base view at POC 4k, a non-output copy of it
(the long-term inter-layer reference) at 4k + 1, second view at 4k + 2.
--fps        content frame rate, for the output level (default: from the MP4 track; Annex B: twice the input level's rate)
--no-copies  no copy pictures: base 2k, second view 2k + 1 (inexact second view, see ARCHITECTURE-bitstream.md B4)
--info       rewrite in memory and print the report only

mvc: rewrites two-view H.264 MVC (Annex B byte stream with both views, or a base-view stream plus --dep with the
non-base view stream, e.g. Blu-ray PIDs 0x1011 / 0x1012 extracted with ffmpeg) into one AVC Annex B stream at twice
the picture rate: base view at POC 2k, second view at POC 2k + 1 (notes:ARCHITECTURE-bitstream-mvc).
--dep        separate non-base view stream, paired with the base stream access unit by access unit
--input-out  also write the input MVC access units (both views, one Annex B stream; e.g. for a reference decoder)
--start-au   skip the first n access units (their parameter sets are kept), as after a seek
Transport streams (.m2ts / .mts / .ssif / .ts): base view stream_type 0x1B and MVC dependent view 0x20 paired by DTS.

Exit status: 0 rewritten, 2 unsupported stream (play the base view in 2D), 3 malformed stream, 1 usage or I/O error."""

/** CLI harness for the bitstream rewriters (P4.1); see notes:ARCHITECTURE-bitstream and xr-scripts/mvhevc-verify.sh. */
fun main(args: Array<String>) {
    exitProcess(XrBitstreamCli.run(args.toList()))
}

object XrBitstreamCli {
    fun run(args: List<String>): Int {
        if (args.firstOrNull() == "mvc") return runMvc(args)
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

    private fun runMvc(args: List<String>): Int {
        var fps: Double? = null
        var info = false
        var dep: String? = null
        var inputOut: String? = null
        var startAu = 0
        val files = ArrayList<String>()
        var i = 1
        while (i < args.size) {
            when (val a = args[i]) {
                "--fps" -> fps = args.getOrNull(++i)?.toDoubleOrNull() ?: return usage()
                "--dep" -> dep = args.getOrNull(++i) ?: return usage()
                "--input-out" -> inputOut = args.getOrNull(++i) ?: return usage()
                "--start-au" -> startAu = args.getOrNull(++i)?.toIntOrNull()?.takeIf { it >= 0 } ?: return usage()
                "--info" -> info = true
                else -> if (a.startsWith("--")) return usage() else files += a
            }
            i++
        }
        if (files.isEmpty() || files.size > 2 || (!info && files.size != 2)) return usage()
        return try {
            mvc(File(files[0]), dep?.let(::File), files.getOrNull(1)?.takeIf { !info }?.let(::File), fps, inputOut?.let(::File), startAu)
        } catch (e: BitstreamException) {
            System.err.println("MALFORMED: ${e.message}")
            3
        } catch (e: java.io.IOException) {
            System.err.println("I/O error: ${e.message}")
            1
        }
    }

    private fun mvc(input: File, dep: File?, output: File?, fps: Double?, inputOut: File?, startAu: Int): Int {
        val accessUnits: List<List<ByteArray>> = if (input.extension.lowercase() in setOf("m2ts", "mts", "ssif", "ts")) {
            // Transport stream: pair the base view PES (stream_type 0x1B) and the dependent view PES (0x20) by DTS.
            val ts = MpegTs.read(input)
            val dependent = ts.dependent
            if (dependent.isNullOrEmpty()) {
                H264AccessUnits.split(NalFraming.splitAnnexB(ts.base.fold(ByteArray(0)) { a, p -> a + p.payload }))
            } else {
                val byTime = dependent.associateBy { it.time }
                val paired = ts.base.mapNotNull { b -> byTime[b.time]?.let { d -> b to d } }
                println("transport stream: base PID 0x%x (%d PES), dependent PID 0x%x (%d PES), %d paired by DTS"
                    .format(ts.basePid, ts.base.size, ts.dependentPid, dependent.size, paired.size))
                paired.map { (b, d) ->
                    NalFraming.splitAnnexB(b.payload) + NalFraming.splitAnnexB(d.payload).filter {
                        val t = it[0].toInt() and 0x1F
                        t != 24 && t != 9
                    }
                }
            }
        } else {
            val base = NalFraming.splitAnnexB(input.readBytes())
            if (dep == null) H264AccessUnits.split(base)
            else H264AccessUnits.merge(H264AccessUnits.split(base), H264AccessUnits.splitDependent(NalFraming.splitAnnexB(dep.readBytes())))
        }
        inputOut?.outputStream()?.buffered()?.use { o -> for (au in accessUnits) o.write(NalFraming.joinAnnexB(au)) }
        val rw = MvcRewriter(MvcRewriter.Options(frameRate = fps))
        val sink = output?.let { BufferedOutputStream(it.outputStream(), 1 shl 20) }
        var result: ParseResult<*> = rw.acceptParameterSets(
            accessUnits.take(startAu).flatten().filter { it.isNotEmpty() && (it[0].toInt() and 0x1F) in setOf(7, 8, 15) },
        )
        var written = 0
        try {
            for ((n, au) in accessUnits.withIndex()) {
                if (n < startAu) continue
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
        println("input: $input${dep?.let { " + $it" } ?: ""} (Annex B, ${accessUnits.size} access units${fps?.let { ", %.3f fps".format(it) } ?: ""})")
        rw.views?.let { println("views: base view id ${it.baseViewId}, second view id ${it.secondViewId}") }
        rw.outputSets?.let { o ->
            val v = o.sps.vui
            println("level: ${o.inputLevelIdc} -> ${o.sps.levelIdc}; max_num_ref_frames ${o.sps.maxNumRefFrames}; frame_num bits ${o.sps.log2MaxFrameNumMinus4 + 4}; POC LSB bits ${o.sps.log2MaxPicOrderCntLsbMinus4 + 4}" +
                (if (v?.bitstreamRestrictionFlag == true) "; dpb ${v.maxDecFrameBuffering} reorder ${v.maxNumReorderFrames}" else ""))
        }
        println("stats: ${rw.stats}")
        println("output: ${output ?: "(none)"}, $written access units")
        return when (val r = result) {
            is ParseResult.Ok -> { println("OK"); 0 }
            is ParseResult.Unsupported -> { println("UNSUPPORTED: ${r.reason}"); 2 }
            is ParseResult.Malformed -> { println("MALFORMED: ${r.reason}"); 3 }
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
