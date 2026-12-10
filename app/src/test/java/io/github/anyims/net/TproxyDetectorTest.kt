package io.github.anyims.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TproxyDetectorTest {

    @Test
    fun detectFromPolicyRulesIdentifiesBox4MagiskAndMihomoIpv4Tproxy() {
        val ipRuleV4 = """
            0:      from all lookup local
            10000:  from all fwmark 0xc0000/0xd0000 lookup 99
            10500:  from all oif wlan0 uidrange 0-0 lookup wlan0
            13000:  from all fwmark 0x10063/0x1ffff lookup wlan0
            16000:  from all fwmark 0x1/0x1 lookup 100
            32000:  from all unreachable
        """.trimIndent()

        val result = TproxyDetector.detectFromPolicyRules(ipRuleV4) { table ->
            when (table) {
                "wlan0" -> "default via 192.168.1.1 dev wlan0 proto static\n192.168.1.0/24 dev wlan0 scope link"
                "100" -> "local default dev lo scope host"
                else -> ""
            }
        }

        assertTrue(result.detected)
        assertTrue(result.isTproxy)
        assertEquals(TproxyDetector.ProxyKind.TPROXY_POLICY_ROUTE, result.kind)
        assertEquals("100", result.matchedTable)
        assertTrue(result.summary.contains("TPROXY"))
        assertTrue(result.summary.contains("100"))
    }

    @Test
    fun detectFromPolicyRulesIdentifiesIpv4ZeroCidrAndIpv6Tproxy() {
        val ipRuleV4 = "15000:  from all fwmark 0x162 lookup 2024"
        val resV4 = TproxyDetector.detectFromPolicyRules(ipRuleV4) { table ->
            if (table == "2024") "local 0.0.0.0/0 dev lo scope host" else ""
        }
        assertTrue(resV4.detected)
        assertTrue(resV4.isTproxy)
        assertEquals("2024", resV4.matchedTable)

        val ipRuleV6 = """
            0:      from all lookup local
            15000:  from all fwmark 0x1/0x1 lookup 2022
        """.trimIndent()
        val resV6 = TproxyDetector.detectFromPolicyRules(ipRuleV6) { table ->
            if (table == "2022") "local ::/0 dev lo proto kernel metric 256 pref medium" else ""
        }
        assertTrue(resV6.detected)
        assertTrue(resV6.isTproxy)
        assertEquals("2022", resV6.matchedTable)
    }

    @Test
    fun detectFromPolicyRulesHasZeroFalsePositivesOnStockAndroidNetd() {
        val stockAndroidRules = """
            0:      from all lookup local
            10000:  from all fwmark 0xc0000/0xd0000 lookup 99
            10500:  from all iif lo oif dummy0 uidrange 0-0 lookup dummy0
            10500:  from all iif lo oif wlan0 uidrange 0-0 lookup wlan0
            13000:  from all fwmark 0x10063/0x1ffff iif lo lookup wlan0
            13000:  from all fwmark 0x10064/0x1ffff iif lo lookup rmnet_data0
            14000:  from all iif lo oif wlan0 lookup wlan0
            15000:  from all fwmark 0x0/0x10000 lookup 99
            19000:  from all fwmark 0x63/0x1ffff iif lo lookup wlan0
            22000:  from all fwmark 0x0/0xffff iif lo lookup wlan0
            32000:  from all unreachable
        """.trimIndent()

        val result = TproxyDetector.detectFromPolicyRules(stockAndroidRules) { table ->
            when (table) {
                "wlan0" -> "default via 192.168.50.1 dev wlan0\n192.168.50.0/24 dev wlan0 proto kernel scope link"
                "rmnet_data0" -> "default via 10.64.0.1 dev rmnet_data0"
                else -> ""
            }
        }

        assertFalse(result.detected)
        assertFalse(result.isTproxy)
        assertEquals(TproxyDetector.ProxyKind.NONE, result.kind)
    }

    @Test
    fun parseNetfilterRulesDetectsIptablesAndNftablesTproxyAndAppUidExemption() {
        val iptablesWithBypass = """
            -N BOX_EXTERNAL
            -N BOX_LOCAL
            -A BOX_LOCAL -m owner --uid-owner 10321 -j RETURN
            -A BOX_EXTERNAL -p udp -j TPROXY --on-port 7893 --on-ip 0.0.0.0 --tproxy-mark 0x1/0x1
        """.trimIndent()

        val hitBypassed = TproxyDetector.parseNetfilterRules(iptablesWithBypass, appUid = 10321)
        assertTrue(hitBypassed.detected)
        assertTrue(hitBypassed.isTproxy)
        assertEquals(TproxyDetector.ProxyKind.TPROXY_NETFILTER, hitBypassed.kind)
        assertEquals(true, hitBypassed.appUidBypassed)

        val hitNotBypassed = TproxyDetector.parseNetfilterRules(iptablesWithBypass, appUid = 10999)
        assertTrue(hitNotBypassed.detected)
        assertEquals(false, hitNotBypassed.appUidBypassed)

        val nftWithBypass = """
            table inet singbox {
                chain prerouting {
                    meta l4proto { tcp, udp } tproxy to :7893 meta mark set 0x1 accept
                }
                chain output {
                    meta skuid { 0, 10321 } return
                    meta mark set 0x1 accept
                }
            }
        """.trimIndent()
        val nftRes = TproxyDetector.parseNetfilterRules("", nftRuleset = nftWithBypass, appUid = 10321)
        assertTrue(nftRes.detected)
        assertTrue(nftRes.isTproxy)
        assertTrue(nftRes.summary.contains("nftables"))
        assertEquals(true, nftRes.appUidBypassed)

        val nftNoUid = TproxyDetector.parseNetfilterRules("", nftRuleset = nftWithBypass, appUid = null)
        assertTrue(nftNoUid.detected)
        assertNull(nftNoUid.appUidBypassed)

        val cleanRes = TproxyDetector.parseNetfilterRules("-P PREROUTING ACCEPT\n-P OUTPUT ACCEPT")
        assertFalse(cleanRes.detected)
    }

    @Test
    fun detectRootTunInterfaceDetectsOnlyWhenAndroidVpnServiceIsInactive() {
        val normalIfaces = listOf("lo", "wlan0", "rmnet_data0", "dummy0", "eth0")
        assertFalse(TproxyDetector.detectRootTunInterface(normalIfaces, androidVpnActive = false).detected)

        val withMetaTun = listOf("wlan0", "rmnet_data0", "Meta")
        val rootTunHit = TproxyDetector.detectRootTunInterface(withMetaTun, androidVpnActive = false)
        assertTrue(rootTunHit.detected)
        assertFalse(rootTunHit.isTproxy)
        assertEquals(TproxyDetector.ProxyKind.ROOT_TUN, rootTunHit.kind)
        assertEquals("Root TUN (Meta)", rootTunHit.summary)

        val withSingbox = listOf("wlan0", "sing-box")
        assertTrue(TproxyDetector.detectRootTunInterface(withSingbox, androidVpnActive = false).detected)

        // When Android VpnService is already active, tun0 belongs to VpnService -> must NOT double-flag Root TUN!
        val withAndroidVpnTun = listOf("wlan0", "tun0")
        assertFalse(TproxyDetector.detectRootTunInterface(withAndroidVpnTun, androidVpnActive = true).detected)
        assertTrue(TproxyDetector.detectRootTunInterface(withAndroidVpnTun, androidVpnActive = false).detected)
    }

    @Test
    fun parseRootProbeFileDetectsRealDeviceTproxyAndIkeUdpBypass() {
        val realDeviceProbe = """
            [META]
            ts=1733745600
            app_uid=10316
            [IP4_RULE]
            0:      from all lookup local
            2024:   from all fwmark 0x1000000/0x1000000 lookup 2024
            10000:  from all fwmark 0xc0000/0xd0000 lookup legacy_system
            16000:  from all fwmark 0x1006a/0x1ffff iif lo lookup rmnet_data4
            [IP6_RULE]
            0:      from all lookup local
            2024:   from all fwmark 0x1000000/0x1000000 lookup 2024
            [LO_TABLES]
            TABLE 2024
            local default dev lo scope host
            [IPTABLES_MANGLE]
            -N BOX_EXTERNAL
            -N BOX_LOCAL
            -A BOX_EXTERNAL -i wlan+ -p udp -j TPROXY --on-port 1536 --on-ip 0.0.0.0 --tproxy-mark 0x1000000/0x1000000
            -A BOX_LOCAL -p udp -m udp --dport 4500 -j RETURN
            -A BOX_LOCAL -p udp -m udp --dport 500 -j RETURN
            -A BOX_LOCAL -p udp -j MARK --set-xmark 0x1000000/0x1000000
        """.trimIndent()

        val bypassedRes = TproxyDetector.parseRootProbeFile(realDeviceProbe)
        assertTrue(bypassedRes.detected)
        assertTrue(bypassedRes.isTproxy)
        assertEquals("2024", bypassedRes.matchedTable)
        assertEquals(false, bypassedRes.appUidBypassed)
        assertEquals(true, bypassedRes.ikeUdpBypassed)
        assertTrue(bypassedRes.isVoWiFiBypassed)
        assertTrue(bypassedRes.summary.contains("表 2024"))
        assertTrue(bypassedRes.summary.contains("UDP 500/4500 已放行"))

        // Without UDP 500/4500 or UID exemption -> isVoWiFiBypassed must be false
        val blockingProbe = realDeviceProbe
            .replace("-A BOX_LOCAL -p udp -m udp --dport 4500 -j RETURN", "")
            .replace("-A BOX_LOCAL -p udp -m udp --dport 500 -j RETURN", "")
        val blockingRes = TproxyDetector.parseRootProbeFile(blockingProbe)
        assertTrue(blockingRes.detected)
        assertTrue(blockingRes.isTproxy)
        assertEquals(false, blockingRes.ikeUdpBypassed)
        assertFalse(blockingRes.isVoWiFiBypassed)

        // Clean stock Android probe -> no TPROXY
        val cleanProbe = """
            [META]
            ts=1733745600
            app_uid=10316
            [IP4_RULE]
            0:      from all lookup local
            10000:  from all fwmark 0xc0000/0xd0000 lookup legacy_system
            [IP6_RULE]
            0:      from all lookup local
            [LO_TABLES]
            [IPTABLES_MANGLE]
            -P PREROUTING ACCEPT
            -P OUTPUT ACCEPT
        """.trimIndent()
        val cleanRes = TproxyDetector.parseRootProbeFile(cleanProbe)
        assertFalse(cleanRes.detected)
        assertFalse(cleanRes.isTproxy)
        assertFalse(cleanRes.isVoWiFiBypassed)
    }

    @Test
    fun parseMassiveIptablesMangleRulesetAfter350CidrLinesDetectsTproxyAndBypasses() {
        val massiveIptables = buildString {
            appendLine("-P PREROUTING ACCEPT")
            appendLine("-P OUTPUT ACCEPT")
            appendLine("-N BOX_EXTERNAL")
            appendLine("-N BOX_LOCAL")
            appendLine("-A PREROUTING -j BOX_EXTERNAL")
            appendLine("-A OUTPUT -j BOX_LOCAL")
            for (i in 1..360) {
                val octet2 = (i / 256) and 0xFF
                val octet3 = i and 0xFF
                appendLine("-A BOX_LOCAL -d 10.$octet2.$octet3.0/24 -j RETURN")
            }
            appendLine("-A BOX_LOCAL -m owner --uid-owner 10316 -j RETURN")
            appendLine("-A BOX_LOCAL -p udp -m multiport --dports 53,500,4500 -j RETURN")
            appendLine("-A BOX_LOCAL -p udp -j MARK --set-xmark 0x1000000/0x1000000")
            appendLine("-A BOX_EXTERNAL -i wlan+ -p udp -j TPROXY --on-port 1536 --on-ip 0.0.0.0 --tproxy-mark 0x1000000/0x1000000")
        }
        assertTrue(massiveIptables.lineSequence().count() > 365)

        val probe = """
            [META]
            ts=1733745600
            app_uid=10316
            [IP4_RULE]
            0:      from all lookup local
            2024:   from all fwmark 0x1000000/0x1000000 lookup 2024
            [IP6_RULE]
            0:      from all lookup local
            [LO_TABLES]
            TABLE 2024
            local default dev lo scope host
            [IPTABLES_MANGLE]
        """.trimIndent() + "\n" + massiveIptables

        val res = TproxyDetector.parseRootProbeFile(probe)
        assertTrue(res.detected)
        assertTrue(res.isTproxy)
        assertEquals("2024", res.matchedTable)
        assertEquals(true, res.appUidBypassed)
        assertEquals(true, res.ikeUdpBypassed)
        assertTrue(res.isVoWiFiBypassed)
        assertTrue(res.summary.contains("已放行本应用"))

        // Different UID still benefits from UDP 500/4500 multiport bypass
        val otherUidRes = TproxyDetector.parseRootProbeFile(probe, appUidOverride = 10999)
        assertTrue(otherUidRes.detected)
        assertEquals(false, otherUidRes.appUidBypassed)
        assertEquals(true, otherUidRes.ikeUdpBypassed)
        assertTrue(otherUidRes.isVoWiFiBypassed)
        assertTrue(otherUidRes.summary.contains("UDP 500/4500 已放行"))
    }

    @Test
    fun parseMassiveNftRulesetAfter350CidrLinesDetectsTproxyCountersAndNegations() {
        val massiveNft = buildString {
            appendLine("table inet singbox {")
            appendLine("\tset chnroute {")
            appendLine("\t\ttype ipv4_addr")
            appendLine("\t\tflags interval")
            appendLine("\t\telements = {")
            for (i in 1..360) {
                val octet2 = (i / 256) and 0xFF
                val octet3 = i and 0xFF
                val suffix = if (i == 360) "" else ","
                appendLine("\t\t\t11.$octet2.$octet3.0/24$suffix")
            }
            appendLine("\t\t}")
            appendLine("\t}")
            appendLine("\tchain prerouting {")
            appendLine("\t\ttype filter hook prerouting priority mangle; policy accept;")
            appendLine("\t\tip daddr @chnroute return")
            appendLine("\t\tmeta l4proto { tcp, udp } tproxy to :7893 meta mark set 0x1 accept")
            appendLine("\t}")
            appendLine("\tchain output {")
            appendLine("\t\ttype route hook output priority mangle; policy accept;")
            for (i in 1..40) {
                appendLine("\t\tip daddr 172.16.$i.0/24 return")
            }
            appendLine("\t\tudp dport { 500, 4500 } counter packets 14 bytes 3200 return")
            appendLine("\t\tmeta skuid { 0, 10300-10350 } counter packets 8 bytes 1024 accept")
            appendLine("\t\tmeta l4proto { tcp, udp } meta mark set 0x1 accept")
            appendLine("\t}")
            appendLine("}")
        }
        assertTrue(massiveNft.lineSequence().count() > 400)

        val probe = """
            [META]
            ts=1733745600
            app_uid=10316
            [IP4_RULE]
            0:      from all lookup local
            16000:  from all fwmark 0x1/0x1 lookup 100
            [IP6_RULE]
            0:      from all lookup local
            [LO_TABLES]
            TABLE 100
            local default dev lo scope host
            [IPTABLES_MANGLE]
            [NFT_RULESET]
        """.trimIndent() + "\n" + massiveNft

        val res = TproxyDetector.parseRootProbeFile(probe)
        assertTrue(res.detected)
        assertTrue(res.isTproxy)
        assertEquals("100", res.matchedTable)
        assertEquals(true, res.appUidBypassed)
        assertEquals(true, res.ikeUdpBypassed)
        assertTrue(res.isVoWiFiBypassed)

        // Separate single-port udp dport 500 / 4500 + meta l4proto udp th dport rules
        val separateNft = """
            table inet box {
                chain prerouting {
                    meta l4proto { tcp, udp } tproxy ip to :7893 meta mark set 0x1 accept
                }
                chain output {
                    meta l4proto udp th dport 500 counter packets 1 bytes 100 return
                    udp dport 4500 counter packets 2 bytes 200 return
                }
            }
        """.trimIndent()
        val sepRes = TproxyDetector.parseNetfilterRules("", nftRuleset = separateNft, appUid = 10316)
        assertTrue(sepRes.detected)
        assertEquals(false, sepRes.appUidBypassed)
        assertEquals(true, sepRes.ikeUdpBypassed)
        assertTrue(sepRes.isVoWiFiBypassed)

        // Negated UID/port or mark-setting rules must NOT false-positive as bypassed
        val negatedNft = """
            table inet box {
                chain prerouting {
                    meta l4proto { tcp, udp } tproxy to :7893 meta mark set 0x1 accept
                }
                chain output {
                    meta skuid != 10316 meta mark set 0x1 accept
                    udp dport 500 meta mark set 0x1 accept
                    udp dport 4500 meta mark set 0x1 accept
                }
            }
        """.trimIndent()
        val negRes = TproxyDetector.parseNetfilterRules("", nftRuleset = negatedNft, appUid = 10316)
        assertTrue(negRes.detected)
        assertEquals(false, negRes.appUidBypassed)
        assertEquals(false, negRes.ikeUdpBypassed)
        assertFalse(negRes.isVoWiFiBypassed)

        val negatedIpt = """
            -A BOX_EXTERNAL -p udp -j TPROXY --on-port 7893 --tproxy-mark 0x1/0x1
            -A BOX_LOCAL -m owner ! --uid-owner 10316 -j RETURN
            -A BOX_LOCAL -p udp ! --dport 500 -j RETURN
            -A BOX_LOCAL -p udp ! --dport 4500 -j RETURN
        """.trimIndent()
        val negIptRes = TproxyDetector.parseNetfilterRules(negatedIpt, appUid = 10316)
        assertTrue(negIptRes.detected)
        assertEquals(false, negIptRes.appUidBypassed)
        assertEquals(false, negIptRes.ikeUdpBypassed)
        assertFalse(negIptRes.isVoWiFiBypassed)
    }
}
