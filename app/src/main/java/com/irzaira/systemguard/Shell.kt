package com.irzaira.systemguard

object Shell {
    fun run(cmd: String): String = try {
        val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
        val out = p.inputStream.bufferedReader().readText() +
                  p.errorStream.bufferedReader().readText()
        p.waitFor()
        out.trim()
    } catch (e: Exception) { "" }

    fun rd(p: String) = run("cat $p 2>/dev/null")
    fun wr(p: String, v: Any) = run("echo '$v' > $p 2>/dev/null && echo ok") == "ok"
    fun ex(p: String) = run("test -e $p && echo y") == "y"
    fun gl(p: String) = run("ls -d $p 2>/dev/null").split("\n").filter { it.isNotBlank() }
    fun isRoot() = run("id -u") == "0"
}
