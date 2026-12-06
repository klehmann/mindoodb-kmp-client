package com.mindoo.db.bridge

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.exists
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** `db.aggregate` and `queryAcross` against the real engine, and the requests the DSL builds. */
class AggregateIntegrationTest {

    private lateinit var dataRoot: Path
    private var sidecar: SidecarProcess? = null

    private val bridgeDir: Path = Paths.get("..", "mindoodb-jvm-bridge").toAbsolutePath().normalize()
    private val indexScript: Path get() = bridgeDir.resolve("dist/index.js")

    @BeforeTest
    fun setup() {
        if (!indexScript.exists()) return
        dataRoot = Files.createTempDirectory("mindoodb-bridge-agg-it")
    }

    @AfterTest
    fun tearDown() {
        sidecar?.stop()
        if (::dataRoot.isInitialized) dataRoot.toFile().deleteRecursively()
    }

    @Test
    fun buildsTheRequest() {
        val request = mindooAggregate {
            filter = field("type") eq "deal"
            idPrefix = listOf("d")
            groupBy("region", "year")
            total("revenue", AggregateOp.Sum, "amount")
            total("n", AggregateOp.Count, "amount")
            orderBy = AggregateOrder.Count
            direction = SortDirection.DESCENDING
            limit = 5
        }
        assertEquals(listOf("region", "year"), request["groupBy"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("sum", request["totals"]!!.jsonObject["revenue"]!!.jsonObject["op"]!!.jsonPrimitive.content)
        assertEquals("count", request["orderBy"]!!.jsonPrimitive.content)
        assertEquals("descending", request["direction"]!!.jsonPrimitive.content)
        assertEquals(5, request["limit"]!!.jsonPrimitive.content.toInt())
        assertEquals(listOf("d"), request["idPrefix"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertFailsWith<IllegalArgumentException> { mindooAggregate { } }
    }

    @Test
    fun queriesAcrossDatabases() {
        if (!indexScript.exists()) {
            println("[integration] skipped: build the sidecar (dist/)")
            return
        }
        runBlocking {
            sidecar = Sidecar.start(indexScript, dataRoot)
            val endpoint = sidecar!!.endpoint
            val created = MindooDBBridge.createTenant(
                endpoint, tenantId = null, adminName = "cn=admin", adminPassword = "adminpw",
                userId = "cn=alice", password = "pwA", databases = listOf("sales", "archive"),
            )
            val session = MindooDBBridge.openSession(endpoint, created.tenantId, "cn=alice", "pwA", listOf("sales", "archive"))
            try {
                session.database("sales").documents.createMany((1..5).map { mapOf("type" to "deal", "amount" to it * 10, "year" to 2026) })
                session.database("archive").documents.createMany((1..4).map { mapOf("type" to "deal", "amount" to it * 10 + 5, "year" to 2020 + it) })
                val sources = listOf(
                    QuerySource("sales"),
                    QuerySource("archive", filter = field("year") gte 2023, origin = "old"),
                )
                val all = session.queryAcross(sources, mindooQuery {
                    filter = field("type") eq "deal"
                    sort("amount", SortDirection.DESCENDING)
                })
                assertEquals(7, all.total)
                // sales: 10…50; archive from 2023 on: 35 (2023), 45 (2024).
                assertEquals(listOf(50, 45, 40, 35, 30, 20, 10), all.rows.map { it.fields["amount"]!!.jsonPrimitive.content.toInt() })
                assertEquals(setOf("sales", "old"), all.rows.map { it.origin }.toSet())

                // Keyset paging across both databases visits every row once.
                val seen = mutableListOf<String>()
                var after: String? = null
                do {
                    val page = session.queryAcross(sources, mindooQuery {
                        filter = field("type") eq "deal"
                        sort("amount", SortDirection.DESCENDING)
                        limit = 3
                        this.after = after
                    })
                    seen += page.rows.map { "${it.origin}/${it.docId}" }
                    after = page.nextCursor
                } while (after != null)
                assertEquals(all.rows.map { "${it.origin}/${it.docId}" }, seen)
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun groupsCountsAndTotals() {
        if (!indexScript.exists()) {
            println("[integration] skipped: build the sidecar (dist/)")
            return
        }
        runBlocking {
            sidecar = Sidecar.start(indexScript, dataRoot)
            val endpoint = sidecar!!.endpoint
            val created = MindooDBBridge.createTenant(
                endpoint, tenantId = null, adminName = "cn=admin", adminPassword = "adminpw",
                userId = "cn=alice", password = "pwA", databases = listOf("sales"),
            )
            val session = MindooDBBridge.openSession(endpoint, created.tenantId, "cn=alice", "pwA", listOf("sales"))
            try {
                val sales = session.database("sales")
                sales.documents.createMany(listOf(
                    mapOf("type" to "deal", "region" to "Nord", "amount" to 100, "tags" to listOf("a", "a", "b")),
                    mapOf("type" to "deal", "region" to "Nord", "amount" to 50, "tags" to listOf("a")),
                    mapOf("type" to "deal", "region" to "Süd", "amount" to "7"),
                    mapOf("type" to "lead", "region" to "Nord", "amount" to 1),
                ))

                val byRegion = sales.aggregate(mindooAggregate {
                    filterFormula = """v.eq(v.field("type"), "deal")"""
                    groupBy("region")
                    total("revenue", AggregateOp.Sum, "amount")
                    total("average", AggregateOp.Avg, "amount")
                    total("withAmount", AggregateOp.Count, "amount")
                })
                assertEquals(3, byRegion.total)
                assertEquals(listOf(JsonPrimitive("Nord"), JsonPrimitive("Süd")), byRegion.groups.map { it.key.single() })
                assertEquals(listOf(2, 1), byRegion.groups.map { it.count })
                assertEquals(mapOf("revenue" to 150.0, "average" to 75.0, "withAmount" to 2.0), byRegion.groups[0].totals)
                // "7" is text, not a number: no sum, but it counts as a value.
                assertEquals(mapOf("revenue" to null, "average" to null, "withAmount" to 1.0), byRegion.groups[1].totals)

                // A list puts a document into a group per distinct element.
                val byTag = sales.aggregate(mindooAggregate {
                    groupBy("tags")
                    orderBy = AggregateOrder.Count
                    direction = SortDirection.DESCENDING
                })
                val counts = byTag.groups.associate { (it.key.single().takeIf { k -> k !is JsonNull }?.jsonPrimitive?.content) to it.count }
                assertEquals(mapOf("a" to 2, "b" to 1, null to 2), counts)
            } finally {
                session.close()
            }
        }
    }
}
