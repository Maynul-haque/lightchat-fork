package bd.desertfox.lightchat

/** P1-2 tests: the private-address classifier. */
fun main() {
    var pass = 0; var fail = 0
    fun ck(name: String, ok: Boolean) { if (ok) pass++ else { fail++; println("FAIL $name") } }
    fun ip4(v: String) = java.net.InetAddress.getByName(v)

    ck("ssrf-1 10.x private", ToolKit.isPrivateInet(ip4("10.0.0.7")))
    ck("ssrf-2 172.16 private", ToolKit.isPrivateInet(ip4("172.16.1.1")))
    ck("ssrf-3 172.31 private", ToolKit.isPrivateInet(ip4("172.31.255.1")))
    ck("ssrf-4 172.32 public", !ToolKit.isPrivateInet(ip4("172.32.0.1")))
    ck("ssrf-5 192.168 private", ToolKit.isPrivateInet(ip4("192.168.1.2")))
    ck("ssrf-6 169.254 private", ToolKit.isPrivateInet(ip4("169.254.169.254")))
    ck("ssrf-7 127.0.0.1 private", ToolKit.isPrivateInet(ip4("127.0.0.1")))
    ck("ssrf-8 cgnat 100.64 private", ToolKit.isPrivateInet(ip4("100.64.0.1")))
    ck("ssrf-9 8.8.8.8 public", !ToolKit.isPrivateInet(ip4("8.8.8.8")))
    ck("ssrf-10 ::1 private", ToolKit.isPrivateInet(ip4("::1")))
    ck("ssrf-11 fe80 private", ToolKit.isPrivateInet(ip4("fe80::1")))
    ck("ssrf-12 fc00 private", ToolKit.isPrivateInet(ip4("fc00::dead")))
    // P2-14: 2001:db8::/32 is documentation space, refused like private.
    ck("ssrf-13 2001:db8 documentation refused", ToolKit.isPrivateInet(ip4("2001:db8::1")))
    ck("ssrf-13b public v6 allowed", !ToolKit.isPrivateInet(ip4("2001:4860:4860::8888")))
    // v4-mapped: ::ffff:10.0.0.5 must read as private
    ck("ssrf-14 v4mapped private", ToolKit.isPrivateInet(java.net.InetAddress.getByName("::ffff:10.0.0.5")))

    println("TestMain9 TOTAL: $pass PASS, $fail FAIL")
    if (fail > 0) kotlin.system.exitProcess(1)
}
