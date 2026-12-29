package com.irzaira.systemguard

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.Pattern
import kotlin.math.max
import kotlin.math.min

data class CpuInfo(val maxKhz: Int, val minKhz: Int)
data class GpuInfo(val type: String, val path: String, val maxHz: Int)
data class Spec(
    val cpu: Map<String, CpuInfo>,
    val gpu: GpuInfo?,
    val paths: Map<String, String?>,
    val prime: List<Int>
)

class Controller(
    private val ctx: Context,
    private val targetFps: Int,
    private val onLog: (String) -> Unit
) {
    private val stop = AtomicBoolean(false)
    private val pubgPkgs = listOf(
        "com.tencent.ig", "com.pubg.imobile", "com.pubg.krmobile", "com.revenant.pubg"
    )

    private var floor = 0.70
    private val floorMin = 0.55
    private val floorMax = 1.00
    private val stepUp = 0.05
    private val stepDown = 0.03
    private val upThresh = 0.92
    private val critThresh = 0.70
    private val downThresh = 0.98
    private val stableThresh = 0.95
    private val utilDownGate = 2.0
    private val tempWarm = 42.0
    private val tempLimit = 45.0
    private val battLow = 20
    private val hystUpS = 6.0
    private val hystDownS = 15.0
    private val warmupTicks = 3
    private val minFrameDelta = 5
    private val normalTickS = 3.0
    private val fastTickS = 1.0
    private val fastModeHoldTicks = 4
    private val jankTriggerCount = 2L
    private val learnMinTicks = 3

    private var lastJ = -1L
    private var lastT = -1L
    private var lastUp = 0.0
    private var lastDown = 0.0
    private var utilT = 0.0
    private var utilTicks = -1L
    private var ticks = 0
    private var prevTickTime = 0.0
    private var stableTicks = 0
    private var fastTicksRemaining = 0
    private var learnedFloor = 0.0

    private val snapFile = File(ctx.filesDir, "pgstab_snapshot.json")
    private val learnedFile = File(ctx.filesDir, "pgstab_learned_${targetFps}.txt")

    fun cancel() { stop.set(true) }

    private fun loadLearned() {
        try {
            if (learnedFile.exists()) {
                learnedFloor = learnedFile.readText().trim().toDoubleOrNull() ?: 0.0
            }
        } catch (_: Exception) { learnedFloor = 0.0 }
    }

    private fun saveLearned() {
        try { learnedFile.writeText(learnedFloor.toString()) } catch (_: Exception) {}
    }

    fun runLoop() {
        if (!Shell.isRoot()) { onLog("[-] root required (Magisk)"); return }
        loadLearned()
        if (learnedFloor > 0.0) {
            floor = maxOf(floor, learnedFloor)
            onLog("[*] learned floor loaded: ${pct(floor)}")
        }
        val spec = discover()
        onLog("[*] prime=${spec.prime} gpu=${spec.gpu?.type ?: "none"} cpus=${spec.cpu.size}")

        onLog("[*] waiting for PUBG...")
        var pkg = ""
        var pid = ""
        val t0 = System.currentTimeMillis()
        while (!stop.get() && System.currentTimeMillis() - t0 < 1_800_000) {
            val p = findPubg()
            if (p != null) { pkg = p.first; pid = p.second; break }
            try { Thread.sleep(2000) } catch (e: InterruptedException) { return }
        }
        if (pkg.isEmpty()) { onLog("[-] timeout"); return }
        onLog("[+] $pkg pid=$pid")

        snapshot()
        applyStatic(spec)
        pinProcess(pid, spec)
        applyFloor(spec, floor)
        resetCounters(pkg)
        onLog("[+] static ok floor=${pct(floor)}")

        prevTickTime = nowSec()
        while (!stop.get()) {
            val sleepS = if (fastTicksRemaining > 0) { fastTicksRemaining--; fastTickS } else normalTickS
            try { Thread.sleep((sleepS * 1000).toLong()) } catch (e: InterruptedException) { break }
            if (stop.get()) break
            val cur = findPubg()
            if (cur == null) { onLog("[*] PUBG exit"); break }
            if (cur.second != pid) {
                onLog("[*] respawn $pid -> ${cur.second}")
                pid = cur.second
                resetCounters(pkg)
                utilT = 0.0; utilTicks = -1L
                pinProcess(pid, spec)
            }
            tick(pkg, pid, spec)
        }
        onLog("[*] restoring...")
        restore()
        onLog("[+] done")
    }

    private fun discover(): Spec {
        val cpus = mutableMapOf<String, CpuInfo>()
        for (i in 0 until 16) {
            val b = "/sys/devices/system/cpu/cpu$i/cpufreq"
            if (!Shell.ex(b)) break
            val mx = Shell.rd("$b/cpuinfo_max_freq").toIntOrNull() ?: 0
            val mn = Shell.rd("$b/cpuinfo_min_freq").toIntOrNull() ?: 0
            if (mx > 0) cpus["$i"] = CpuInfo(mx, mn)
        }
        val gpu: GpuInfo? = run {
            val kgsl = "/sys/class/kgsl/kgsl-3d0/devfreq"
            if (Shell.ex("$kgsl/max_freq"))
                GpuInfo("kgsl", kgsl, Shell.rd("$kgsl/max_freq").toIntOrNull() ?: 0)
            else
                Shell.gl("/sys/devices/platform/*.mali/devfreq/*")
                    .firstOrNull { Shell.ex("$it/max_freq") }
                    ?.let { GpuInfo("mali", it, Shell.rd("$it/max_freq").toIntOrNull() ?: 0) }
        }
        val paths = mutableMapOf<String, String?>()
        paths["uclamp_min"] = if (Shell.ex("/proc/sys/kernel/sched_util_clamp_min")) "/proc/sys/kernel/sched_util_clamp_min" else null
        paths["uclamp_max"] = if (Shell.ex("/proc/sys/kernel/sched_util_clamp_max")) "/proc/sys/kernel/sched_util_clamp_max" else null
        paths["stune_boost"] = if (Shell.ex("/dev/stune/top-app/schedtune.boost")) "/dev/stune/top-app/schedtune.boost" else null
        paths["battery"] = if (Shell.ex("/sys/class/power_supply/battery/capacity")) "/sys/class/power_supply/battery/capacity" else null
        paths["charging"] = if (Shell.ex("/sys/class/power_supply/battery/status")) "/sys/class/power_supply/battery/status" else null
        val mx = cpus.values.maxOfOrNull { it.maxKhz } ?: 0
        val prime = cpus.filter { it.value.maxKhz == mx }.map { it.key.toInt() }
        return Spec(cpus, gpu, paths, prime)
    }

    private fun findPubg(): Pair<String, String>? {
        for (p in pubgPkgs) {
            val pid = Shell.run("pidof $p")
            if (pid.isNotBlank()) return p to pid.split(" ").first()
        }
        return null
    }

    private fun resetCounters(pkg: String) {
        val (j, t) = sampleFrames(pkg)
        lastJ = j; lastT = t
    }

    private fun sampleFrames(pkg: String): Pair<Long, Long> {
        val out = Shell.run("dumpsys gfxinfo $pkg 2>/dev/null")
        if (out.isBlank()) return -1L to -1L
        var j = -1L; var t = -1L
        val pj = Pattern.compile("Janky frames[^:]*:\\s*(\\d+)")
        val pt = Pattern.compile("Total frames[^:]*:\\s*(\\d+)")
        for (line in out.lines()) {
            if (line.contains("Janky frames")) {
                val m = pj.matcher(line); if (m.find()) j = m.group(1).toLongOrNull() ?: -1L
            }
            if (line.contains("Total frames")) {
                val m = pt.matcher(line); if (m.find()) t = m.group(1).toLongOrNull() ?: -1L
            }
        }
        return j to t
    }

    private fun sampleTemp(): Double? {
        var worst: Double? = null
        for (p in Shell.gl("/sys/class/thermal/thermal_zone*")) {
            val tp = Shell.rd("$p/type").lowercase()
            if (!listOf("cpu", "soc", "gpu", "tsens", "ap", "skin").any { tp.contains(it) }) continue
            val v = Shell.rd("$p/temp")
            val n = v.toIntOrNull() ?: continue
            val c = if (n > 1000) n / 1000.0 else n.toDouble()
            if (worst == null || c > worst) worst = c
        }
        return worst
    }

    private fun sampleBattery(spec: Spec): Pair<Int?, Boolean> {
        val p = spec.paths["battery"] ?: return null to false
        val cap = Shell.rd(p).toIntOrNull()
        val st = Shell.rd(spec.paths["charging"] ?: "")
        return cap to st.contains("Charging")
    }

    private fun sampleUtil(pid: String): Double? {
        val stat = Shell.rd("/proc/$pid/stat")
        if (stat.isBlank()) return null
        val close = stat.lastIndexOf(')')
        if (close < 0) return null
        val fields = stat.substring(close + 2).split(" ")
        if (fields.size < 13) return null
        val utime = fields[11].toLongOrNull() ?: return null
        val stime = fields[12].toLongOrNull() ?: return null
        val ticksNow = utime + stime
        val now = nowSec()
        if (utilTicks < 0) { utilT = now; utilTicks = ticksNow; return null }
        val dt = now - utilT
        val dticks = ticksNow - utilTicks
        utilT = now; utilTicks = ticksNow
        if (dt <= 0) return null
        return dticks / 100.0 / dt
    }

    private fun tick(pkg: String, pid: String, spec: Spec) {
        ticks++
        val now = nowSec()
        val elapsed = now - prevTickTime
        prevTickTime = now

        val (j, t) = sampleFrames(pkg)
        val dt = if (t >= 0 && lastT >= 0) max(0L, t - lastT) else 0L
        val dj = if (j >= 0 && lastJ >= 0) max(0L, j - lastJ) else 0L
        if (j >= 0) lastJ = j
        if (t >= 0) lastT = t

        val temp = sampleTemp()
        val (batt, charging) = sampleBattery(spec)
        val util = sampleUtil(pid)

        if (ticks <= warmupTicks) {
            log("[${nowStr()}] floor=${pct(floor)} warmup")
            return
        }

        if (dt < minFrameDelta || elapsed <= 0) {
            var note = "no-frames"
            if (temp != null && temp > tempWarm && (now - lastDown) > hystDownS) {
                floor = max(floorMin, floor - stepDown)
                lastDown = now
                applyFloor(spec, floor)
                note = "down-thermal"
            }
            log("[${nowStr()}] floor=${pct(floor)} t=${fmt(temp)} $note")
            return
        }

        val fps = dt / elapsed
        val canUp = (temp == null || temp < tempLimit) &&
                    (batt == null || charging || batt > battLow)

        var note = "hold"
        var changed = false

        if (dj >= jankTriggerCount) {
            fastTicksRemaining = fastModeHoldTicks
            stableTicks = 0
            if (canUp) {
                if (learnedFloor > 0.0 && floor < learnedFloor + 0.05) {
                    floor = min(floorMax, max(learnedFloor + 0.05, floor + stepUp * 2))
                    note = "jump-learned"
                } else {
                    floor = min(floorMax, floor + stepUp * 2)
                    note = "jank-up"
                }
                lastUp = now
                changed = true
            } else {
                note = "jank-hold"
            }
        } else {
            when {
                fps < targetFps * critThresh -> if (canUp) {
                    floor = min(floorMax, floor + stepUp * 2)
                    lastUp = now
                    note = "up-crit"
                    changed = true
                }
                fps < targetFps * upThresh -> if (canUp && (now - lastUp) > hystUpS) {
                    floor = min(floorMax, floor + stepUp)
                    lastUp = now
                    note = "up"
                    changed = true
                }
                fps > targetFps * downThresh -> {
                    val thermalDown = temp != null && temp > tempWarm
                    val utilDown = util != null && util < utilDownGate
                    val roomAbove = learnedFloor == 0.0 || floor > learnedFloor + 0.02
                    if ((thermalDown || utilDown) && roomAbove && (now - lastDown) > hystDownS) {
                        floor = max(floorMin, floor - stepDown)
                        lastDown = now
                        note = "down"
                        changed = true
                    }
                }
            }
        }

        if (fps >= targetFps * stableThresh && dj < jankTriggerCount) {
            stableTicks++
            if (stableTicks >= learnMinTicks && floor > learnedFloor) {
                learnedFloor = floor
                saveLearned()
            }
        } else {
            stableTicks = 0
        }

        if (changed) applyFloor(spec, floor)
        val lf = if (learnedFloor > 0.0) pct(learnedFloor) else "-"
        log("[${nowStr()}] floor=${pct(floor)} L=$lf fps=${"%.1f".format(fps)} j=$dj t=${fmt(temp)} u=${fmt(util)} $note")
    }

    private fun applyFloor(spec: Spec, ratio: Double) {
        for ((i, c) in spec.cpu) {
            val b = "/sys/devices/system/cpu/cpu$i/cpufreq"
            val tgt = (c.maxKhz * ratio).toInt()
            Shell.wr("$b/scaling_min_freq", tgt)
            Shell.wr("$b/scaling_max_freq", c.maxKhz)
            Shell.wr("$b/scaling_governor", "performance")
        }
        spec.gpu?.let { g ->
            val tgt = (g.maxHz * ratio).toInt()
            Shell.wr("${g.path}/min_freq", tgt)
            Shell.wr("${g.path}/max_freq", g.maxHz)
            Shell.wr("${g.path}/governor", "performance")
        }
        spec.paths["uclamp_min"]?.let { Shell.wr(it, (1024 * ratio).toInt()) }
        spec.paths["uclamp_max"]?.let { Shell.wr(it, 1024) }
        spec.paths["stune_boost"]?.let { Shell.wr(it, 100) }
    }

    private fun applyStatic(spec: Spec) {
        for (i in 0 until 16) {
            val b = "/sys/devices/system/cpu/cpu$i/cpuidle"
            if (!Shell.ex(b)) break
            for (p in Shell.gl("$b/state*")) {
                val idx = p.substringAfterLast("state").toIntOrNull() ?: continue
                if (idx > 1) Shell.wr("$p/disable", 1)
            }
        }
        for (p in Shell.gl("/sys/class/thermal/thermal_zone*/mode")) Shell.wr(p, "disabled")
        for (p in Shell.gl("/sys/block/*/queue/scheduler"))
            if (Shell.rd(p).contains("noop")) Shell.wr(p, "noop")
        Shell.wr("/proc/sys/vm/swappiness", 10)
        Shell.run("pm trim-caches 99999999999")
        Shell.wr("/proc/sys/vm/drop_caches", 3)
        for (k in listOf("window_animation_scale", "transition_animation_scale", "animator_duration_scale"))
            Shell.run("settings put global $k 0.0")
        for (p in pubgPkgs) {
            if (Shell.run("pm path $p").isNotBlank()) {
                Shell.run("cmd game mode performance $p")
                Shell.run("cmd game downscale 1.0 $p")
            }
        }
    }

    private fun pinProcess(pid: String, spec: Spec) {
        if (spec.prime.isNotEmpty()) {
            val cpus = spec.prime.joinToString(",")
            Shell.run("taskset -a -p -c $cpus $pid")
        }
        Shell.wr("/proc/$pid/oom_score_adj", -1000)
    }

    private fun snapshot() {
        val sb = StringBuilder("{")
        val cpuParts = mutableListOf<String>()
        for (i in 0 until 16) {
            val b = "/sys/devices/system/cpu/cpu$i/cpufreq"
            if (!Shell.ex(b)) break
            cpuParts.add("\"$i\":{\"min\":\"${Shell.rd("$b/scaling_min_freq")}\",\"max\":\"${Shell.rd("$b/scaling_max_freq")}\",\"gov\":\"${Shell.rd("$b/scaling_governor")}\"}")
        }
        sb.append("\"cpu\":{").append(cpuParts.joinToString(",")).append("},")

        val gpParts = mutableListOf<String>()
        val gpaths = mutableListOf("/sys/class/kgsl/kgsl-3d0/devfreq")
        gpaths.addAll(Shell.gl("/sys/devices/platform/*.mali/devfreq/*"))
        for (gp in gpaths) {
            if (!Shell.ex("$gp/min_freq")) continue
            gpParts.add("\"$gp\":{\"min\":\"${Shell.rd("$gp/min_freq")}\",\"max\":\"${Shell.rd("$gp/max_freq")}\",\"gov\":\"${Shell.rd("$gp/governor")}\"}")
        }
        sb.append("\"gpu\":{").append(gpParts.joinToString(",")).append("},")

        val miscParts = mutableListOf<String>()
        for (p in listOf("/proc/sys/kernel/sched_util_clamp_min", "/proc/sys/kernel/sched_util_clamp_max",
                         "/dev/stune/top-app/schedtune.boost", "/proc/sys/vm/swappiness")) {
            if (Shell.ex(p)) miscParts.add("\"$p\":\"${Shell.rd(p)}\"")
        }
        sb.append("\"misc\":{").append(miscParts.joinToString(",")).append("},")

        val thermParts = mutableListOf<String>()
        for (p in Shell.gl("/sys/class/thermal/thermal_zone*/mode"))
            thermParts.add("\"$p\":\"${Shell.rd(p)}\"")
        sb.append("\"thermal\":{").append(thermParts.joinToString(",")).append("},")

        val idleParts = mutableListOf<String>()
        for (i in 0 until 16) {
            val b = "/sys/devices/system/cpu/cpu$i/cpuidle"
            if (!Shell.ex(b)) break
            for (p in Shell.gl("$b/state*"))
                idleParts.add("\"$p\":\"${Shell.rd("$p/disable")}\"")
        }
        sb.append("\"cpuidle\":{").append(idleParts.joinToString(",")).append("},")

        val ioParts = mutableListOf<String>()
        for (p in Shell.gl("/sys/block/*/queue/scheduler"))
            ioParts.add("\"$p\":\"${Shell.rd(p).split(" ").firstOrNull() ?: ""}\"")
        sb.append("\"io\":{").append(ioParts.joinToString(",")).append("},")

        val animParts = mutableListOf<String>()
        for (k in listOf("window_animation_scale", "transition_animation_scale", "animator_duration_scale"))
            animParts.add("\"$k\":\"${Shell.run("settings get global $k")}\"")
        sb.append("\"anim\":{").append(animParts.joinToString(",")).append("}")

        sb.append("}")
        snapFile.writeText(sb.toString())
    }

    private fun restore() {
        if (!snapFile.exists()) return
        try {
            val o = JSONObject(snapFile.readText())
            o.optJSONObject("cpu")?.let { c ->
                for (key in c.keys()) {
                    val obj = c.getJSONObject(key)
                    val b = "/sys/devices/system/cpu/cpu$key/cpufreq"
                    obj.optString("max").takeIf { it.isNotEmpty() }?.let { Shell.wr("$b/scaling_max_freq", it) }
                    obj.optString("min").takeIf { it.isNotEmpty() }?.let { Shell.wr("$b/scaling_min_freq", it) }
                    obj.optString("gov").takeIf { it.isNotEmpty() }?.let { Shell.wr("$b/scaling_governor", it) }
                }
            }
            o.optJSONObject("gpu")?.let { g ->
                for (key in g.keys()) {
                    val obj = g.getJSONObject(key)
                    obj.optString("max").takeIf { it.isNotEmpty() }?.let { Shell.wr("$key/max_freq", it) }
                    obj.optString("min").takeIf { it.isNotEmpty() }?.let { Shell.wr("$key/min_freq", it) }
                    obj.optString("gov").takeIf { it.isNotEmpty() }?.let { Shell.wr("$key/governor", it) }
                }
            }
            o.optJSONObject("misc")?.let { m ->
                for (key in m.keys()) { val v = m.optString(key); if (v.isNotEmpty()) Shell.wr(key, v) }
            }
            o.optJSONObject("thermal")?.let { t ->
                for (key in t.keys()) { val v = t.optString(key); if (v.isNotEmpty()) Shell.wr(key, v) }
            }
            o.optJSONObject("cpuidle")?.let { c ->
                for (key in c.keys()) { val v = c.optString(key); if (v.isNotEmpty()) Shell.wr(key, v) }
            }
            o.optJSONObject("io")?.let { io ->
                for (key in io.keys()) { val v = io.optString(key); if (v.isNotEmpty()) Shell.wr(key, v) }
            }
            o.optJSONObject("anim")?.let { a ->
                for (key in a.keys()) { val v = a.optString(key); if (v.isNotEmpty()) Shell.run("settings put global $key $v") }
            }
        } catch (e: Exception) {
            onLog("[!] restore err: ${e.message}")
        }
        snapFile.delete()
    }

    private fun pct(f: Double) = "${(f * 100).toInt()}%"
    private fun fmt(v: Double?) = if (v == null) "?" else "%.1f".format(v)
    private fun nowSec() = System.currentTimeMillis() / 1000.0
    private fun nowStr() = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
    private fun log(m: String) = onLog(m)
}
