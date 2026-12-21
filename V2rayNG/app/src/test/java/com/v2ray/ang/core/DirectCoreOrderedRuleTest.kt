package com.v2ray.ang.core

import com.v2ray.ang.ui.mobile.DirectCoreOrderedRules
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DirectCoreOrderedRuleTest {
    @Test
    fun `overlapping rules are reordered without reserializing rule syntax`() {
        val original = "\uFEFF[Rule]\r\n# broad\r\nDOMAIN-SUFFIX,example.com,DIRECT\r\n" +
            "# specific\r\nRULE-SET,isp-sites,ISP\r\n" +
            "MATCH,{\"port\":\"443\",\"network\":\"udp\"},REJECT\r\nFINAL,默认代理\r\n# end\r\n"
        val model = DirectCoreOrderedRules.parse(original)
        assertEquals(original, model.text())
        val moved = model.move(model.rows[1].id, model.rows[0].id)
        assertEquals(
            "\uFEFF[Rule]\r\n# specific\r\nRULE-SET,isp-sites,ISP\r\n" +
                "# broad\r\nDOMAIN-SUFFIX,example.com,DIRECT\r\n" +
                "MATCH,{\"port\":\"443\",\"network\":\"udp\"},REJECT\r\nFINAL,默认代理\r\n# end\r\n",
            moved.text(),
        )
        assertEquals(model.rows[1].id, moved.rows[0].id)
        assertEquals(model.rows.last(), moved.rows.last())
        assertEquals(moved.text(), moved.move(moved.rows[0].id, moved.rows.last().id).text())
    }

    @Test
    fun `duplicate lines retain independent identities and final cannot move or delete`() {
        val model = DirectCoreOrderedRules.parse("DOMAIN,a.test,DIRECT\nDOMAIN,a.test,DIRECT\nFINAL,ISP")
        assertEquals(3, model.rows.map { it.id }.toSet().size)
        assertEquals(model.text(), model.delete(model.rows.last().id).text())
        assertEquals(model.text(), model.move(model.rows.last().id, model.rows[0].id).text())
        val inserted = model.add("DOMAIN,b.test,ISP")
        assertEquals("DOMAIN,b.test,ISP", inserted.rows[2].line)
        assertTrue(inserted.rows.last().isFinal)
        assertEquals("FINAL,another", inserted.edit(inserted.rows.last().id, "FINAL,another").rows.last().line)
        assertEquals(inserted.text(), inserted.edit(inserted.rows[1].id, "FINAL,another").text())
        assertEquals(inserted.text(), inserted.edit(inserted.rows[1].id, "A\nB").text())
    }

    @Test
    fun `invalid ordering is not silently normalized`() {
        val text = "FINAL,ISP\nDOMAIN,a.test,DIRECT\n"
        val model = DirectCoreOrderedRules.parse(text)
        assertFalse(model.canReorder)
        assertEquals(text, model.text())
        assertEquals(text, model.move(model.rows[1].id, model.rows[0].id).text())
    }
    @Test
    fun `policy assignment changes only exact policy token for typed and set rules`() {
        val text = "# keep\nDOMAIN,example.com, DIRECT ,port=80,443,network=tcp\n" +
            "DOMAIN-REGEX,^a{1,3},b$,DIRECT,network=tcp\n" +
            "GEOSITE,google@cn,DIRECT\nRULE-SET,custom-domain-set,old\n" +
            "IP-CIDR,10.0.0.0/8,DIRECT,no-resolve\nFINAL,default\n"
        var model = DirectCoreOrderedRules.parse(text)
        assertEquals(listOf("DIRECT", "DIRECT", "DIRECT", "old", "DIRECT", "default"), model.rows.map { it.policy })
        for (row in model.rows.dropLast(1)) model = model.assignPolicy(row.id, "ISP")
        assertEquals(
            "# keep\nDOMAIN,example.com, ISP ,port=80,443,network=tcp\n" +
                "DOMAIN-REGEX,^a{1,3},b$,ISP,network=tcp\n" +
                "GEOSITE,google@cn,ISP\nRULE-SET,custom-domain-set,ISP\n" +
                "IP-CIDR,10.0.0.0/8,ISP,no-resolve\nFINAL,default\n",
            model.text(),
        )
        assertEquals(model.text(), model.assignPolicy(model.rows.last().id, "DIRECT").text())
        assertEquals(model.text(), model.assignPolicy(model.rows.first().id, "bad,alias").text())
        assertEquals("ISP", model.assignPolicy(model.rows.last().id, "ISP").rows.last().policy)
    }

    @Test
    fun `MATCH policy assignment keeps quoted JSON braces escaped quotes and commas untouched`() {
        val raw = """MATCH, {"domain":["regexp:x{1,3}","regexp:\"quoted,}"],"port":"80,443"} , DIRECT  """
        val model = DirectCoreOrderedRules.parse(raw + "\nFINAL,default")
        assertEquals("DIRECT", model.rows.first().policy)
        assertEquals(raw.replace(" DIRECT  ", " ISP  ") + "\nFINAL,default", model.assignPolicy(model.rows.first().id, "ISP").text())
    }
}
