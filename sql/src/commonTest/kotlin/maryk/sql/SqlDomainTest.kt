package maryk.sql

import kotlinx.coroutines.flow.toList
import kotlinx.datetime.LocalTime
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.EnumDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.enum
import maryk.core.properties.definitions.fixedBytes
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.reference
import maryk.core.properties.definitions.time
import maryk.core.properties.types.numeric.Float32
import maryk.core.properties.types.numeric.UInt64
import maryk.core.properties.types.Bytes
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.datastore.memory.InMemoryDataStore
import maryk.test.models.Option
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private object SqlDomainModel : RootDataModel<SqlDomainModel>(
    keyDefinition = { SqlDomainModel.id.ref() },
    indexes = { listOf(SqlDomainModel.at.ref(), SqlDomainModel.payload.ref()) },
) {
    val id by number(1u, UInt64, final = true)
    val at by time(2u)
    val kind by enum(3u, enum = Option)
    val target by reference(4u, dataModel = { SqlTestModel })
    val approximate by number(5u, Float32)
    val payload by fixedBytes(6u, byteSize = 2)
    val kinds by list(7u, valueDefinition = EnumDefinition(enum = Option), required = false)
    val labels by map(8u, keyDefinition = EnumDefinition(enum = Option), valueDefinition = StringDefinition(), required = false)
}

class SqlDomainTest {
    @Test fun windowDefaultsAndConditionalResultsPreserveDomainsInEitherOrder() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel, 2u to SqlDomainModel))
        try {
            val sql = MarykSql.create(store, options = SqlOptions(allowTableScan = true))
            val target = SqlTestModel.key(SqlTestModel.create { id with 2uL })
            sql.execute(
                "INSERT INTO SqlDomainModel (id, at, kind, target, approximate, payload) VALUES (1, TIME '12:00:00', 'V1', ?, 2.5e0, CAST('AQI' AS BINARY))",
                listOf(SqlValue.Key("SqlTestModel", target)),
            )
            val v2 = SqlValue.Enum("Option", 2u, "V2")
            for (expression in listOf(
                "LEAD(kind, 1, 'VERSION2') OVER (ORDER BY id)",
                "LAG('VERSION2', 0, kind) OVER (ORDER BY id)",
                "CASE WHEN TRUE THEN 'V2' ELSE kind END",
                "COALESCE('V2', kind)",
            )) {
                assertEquals(v2, sql.query("SELECT $expression FROM SqlDomainModel").rows.single()[0], expression)
            }
            assertEquals(SqlValue.Null, sql.query("SELECT NULLIF(kind, 'V1') FROM SqlDomainModel").rows.single()[0])
            val prepared = sql.prepare("SELECT LAG(?, 0, kind) OVER (ORDER BY id) FROM SqlDomainModel")
            assertEquals(v2, prepared.execute(listOf(SqlValue.Text("VERSION2"))).rows.toList().single()[0])
            for (expression in listOf(
                "LAG(__key, 1, target) OVER (ORDER BY id)",
                "LEAD(kind, 1, 'V2(1)') OVER (ORDER BY id)",
                "COALESCE(__key, target)",
                "CASE WHEN TRUE THEN target ELSE __key END",
            )) {
                assertEquals(SqlErrorCode.BINDING, assertFailsWith<SqlException> {
                    sql.prepare("SELECT $expression FROM SqlDomainModel")
                }.code, expression)
            }
        } finally { store.close() }
    }

    @Test fun indexedOrderIncludesDeletedRowsWhenRequested() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel, 2u to SqlDomainModel))
        try {
            val sql = MarykSql.create(store, options = SqlOptions(allowTableScan = true, pageSize = 1))
            val target = SqlTestModel.key(SqlTestModel.create { id with 1uL })
            for (id in 1..3) {
                store.execute(SqlDomainModel.add(SqlDomainModel.create {
                    this.id with id.toULong()
                    at with LocalTime(15 - id, 0)
                    kind with Option.V2
                    this.target with target
                    approximate with 2.5f
                    payload with Bytes(byteArrayOf(1, 2))
                }))
            }
            assertEquals(1, sql.execute("DELETE FROM SqlDomainModel WHERE id = 3").affectedRows)
            val query = "SELECT id FROM SqlDomainModel WHERE at IS NOT NULL ORDER BY at LIMIT 2"
            assertEquals(listOf(2uL, 1uL), sql.query(query).rows.map { (it[0] as SqlValue.UInt64).value })
            assertEquals(listOf(3uL, 2uL), sql.query(query, readOptions = SqlReadOptions(filterSoftDeleted = false)).rows.map { (it[0] as SqlValue.UInt64).value })
        } finally { store.close() }
    }

    @Test fun referenceWritesUseNativeKeysAndEnumNames() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel, 2u to SqlDomainModel))
        try {
            val sql = MarykSql.create(store, options = SqlOptions(allowTableScan = true))
            val target = SqlTestModel.key(SqlTestModel.create { id with 2uL })
            assertEquals(1, sql.execute(
                "INSERT INTO SqlDomainModel (id, at, kind, target, approximate, payload) VALUES (1, TIME '12:00:00', 'V2', ?, 2.5e0, CAST('AQI' AS BINARY))",
                listOf(SqlValue.Key("SqlTestModel", target)),
            ).affectedRows)
            val row = sql.query("SELECT __key, target, kind FROM SqlDomainModel").rows.single()
            assertEquals(SqlValue.Key("SqlTestModel", target), row[1])
            assertEquals(SqlValue.Enum("Option", 2u, "V2"), row[2])
            assertEquals(SqlValue.Float64(2.5), sql.query("SELECT approximate FROM SqlDomainModel WHERE approximate = 2.5e0").rows.single()[0])
            assertEquals(SqlValue.Float64(2.5), sql.query("SELECT approximate FROM SqlDomainModel WHERE approximate < 1e100").rows.single()[0])
            val invalid = assertFailsWith<SqlException> {
                sql.execute("UPDATE SqlDomainModel SET approximate = 1e100 WHERE __key = ?", listOf(row[0]))
            }
            assertEquals(SqlErrorCode.TYPE, invalid.code)
            assertEquals(SqlValue.Float64(2.5), sql.query("SELECT approximate FROM SqlDomainModel WHERE __key = ?", listOf(row[0])).rows.single()[0])
            assertEquals(1, sql.execute("UPDATE SqlDomainModel SET target = ?, kind = 'V1' WHERE __key = ?", listOf(SqlValue.Text(target.toString()), row[0])).affectedRows)
        } finally { store.close() }
    }

    @Test fun enumAndReferenceTextConversionsUseDefinitionsAndValidateParameters() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel, 2u to SqlDomainModel))
        try {
            val key = SqlTestModel.key(SqlTestModel.create { id with 2uL })
            store.execute(SqlDomainModel.add(SqlDomainModel.create {
                id with 1uL
                at with LocalTime(12, 0)
                kind with Option.V2
                target with key
                approximate with 2.5f
                payload with Bytes(byteArrayOf(1, 2))
            }))
            val sql = MarykSql.create(store, options = SqlOptions(allowTableScan = true))
            assertEquals(SqlValue.UInt64(1u), sql.query("SELECT id FROM SqlDomainModel WHERE kind = 'VERSION2' AND target = ?", listOf(SqlValue.Text(key.toString()))).rows.single()[0])
            val prepared = sql.prepare("SELECT id FROM SqlDomainModel WHERE kind = ?")
            assertEquals(1, sql.query("SELECT id FROM SqlDomainModel WHERE kind = ?", listOf(SqlValue.Enum("Option", 2u, "V2"))).rows.size)
            assertEquals(SqlErrorCode.PARAMETER, assertFailsWith<SqlException> { prepared.execute(listOf(SqlValue.Enum("Option", 1u, "V2"))) }.code)
            assertEquals(SqlErrorCode.BINDING, assertFailsWith<SqlException> { sql.prepare("SELECT id FROM SqlDomainModel WHERE kind = 'V2(1)'") }.code)
            // The stored precision is seconds. A subsecond comparison is still valid SQL.
            assertEquals(1, sql.query("SELECT id FROM SqlDomainModel WHERE at < TIME '12:00:00.001'").rows.size)
            assertEquals(1, sql.query("SELECT id FROM SqlDomainModel WHERE CAST(approximate AS FLOAT64) > CAST(2.0e0 AS FLOAT64)").rows.size)
            // Comparison values need not have the stored property's fixed width.
            assertEquals(1, sql.query("SELECT id FROM SqlDomainModel WHERE payload > CAST('AA' AS BINARY)").rows.size)
        } finally { store.close() }
    }

    @Test fun forwardUnknownEnumsRetainTheirIndexesAcrossReadsAndWrites() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel, 2u to SqlDomainModel))
        try {
            val sql = MarykSql.create(store, options = SqlOptions(allowTableScan = true, pageSize = 1))
            val reference = SqlTestModel.key(SqlTestModel.create { id with 1uL })
            store.execute(SqlDomainModel.add(SqlDomainModel.create {
                id with 1uL
                at with LocalTime(12, 0)
                kind with Option.resolve(513u)!!
                target with reference
                approximate with 2.5f
                payload with Bytes(byteArrayOf(1, 2))
            }))
            val projected = sql.query("SELECT kind FROM SqlDomainModel WHERE id = 1").rows.single()[0]
            assertEquals(SqlValue.Enum("Option", 513u, "%Unknown"), projected)
            val lookup = "SELECT id FROM SqlDomainModel WHERE kind = ? ORDER BY __key DESC"
            assertEquals(SqlValue.UInt64(1u), sql.query(lookup, listOf(projected)).rows.single()[0])

            val insert = "INSERT INTO SqlDomainModel (id, at, kind, target, approximate, payload) VALUES "
            val targetParameter = SqlValue.Key("SqlTestModel", reference)
            assertEquals(1, sql.execute(
                insert + "(2, TIME '12:00:00', 'Future(513)', ?, 2.5e0, CAST('AQI' AS BINARY))",
                listOf(targetParameter),
            ).affectedRows)
            assertEquals(1, sql.execute(
                insert + "(3, TIME '12:00:00', ?, ?, 2.5e0, CAST('AQI' AS BINARY))",
                listOf(SqlValue.Text("Future(513)"), targetParameter),
            ).affectedRows)
            val rows = sql.query(lookup, listOf(projected)).rows
            assertEquals(listOf(3uL, 2uL, 1uL), rows.map { (it[0] as SqlValue.UInt64).value })

            assertEquals(1, sql.execute(
                "UPDATE SqlDomainModel SET kind = ? WHERE id = 3",
                listOf(SqlValue.Enum("Option", 617u, "Future")),
            ).affectedRows)
            val key = SqlDomainModel.key(SqlDomainModel.create { id with 3uL })
            val stored = store.execute(SqlDomainModel.get(key)).values.single().values { kind }
            assertEquals(617u, stored?.index)
            assertEquals(SqlValue.Enum("Option", 617u, "%Unknown"),
                sql.query("SELECT kind FROM SqlDomainModel WHERE id = 3").rows.single()[0])
            assertEquals(SqlErrorCode.PARAMETER, assertFailsWith<SqlException> {
                sql.prepare(lookup).execute(listOf(SqlValue.Enum("Option", 1u, "Future")))
            }.code)
        } finally { store.close() }
    }

    @Test fun unnestedEnumsKeepTheirDomainForTypedParametersAndLiterals() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel, 2u to SqlDomainModel))
        try {
            val sql = MarykSql.create(store, options = SqlOptions(allowTableScan = true, pageSize = 1))
            val forward = checkNotNull(Option.resolve(513u))
            val reference = SqlTestModel.key(SqlTestModel.create { id with 1uL })
            store.execute(SqlDomainModel.add(SqlDomainModel.create {
                id with 1uL
                at with LocalTime(12, 0)
                kind with Option.V1
                target with reference
                approximate with 2.5f
                payload with Bytes(byteArrayOf(1, 2))
                kinds with listOf(forward, Option.V1, forward)
                labels with mapOf(forward to "forward", Option.V1 to "known")
            }))

            val list = sql.prepare("""
                SELECT e.ordinality FROM SqlDomainModel d CROSS JOIN UNNEST(d.kinds) WITH ORDINALITY e
                WHERE e.value = ? ORDER BY e.ordinality
            """.trimIndent())
            val found = list.execute(listOf(SqlValue.Enum("Option", 513u, "%Unknown"))).rows.toList()
            assertEquals(listOf(SqlValue.Int64(1), SqlValue.Int64(3)), found.map { it[0] })
            assertEquals(SqlErrorCode.PARAMETER, assertFailsWith<SqlException> {
                list.execute(listOf(SqlValue.Enum("Other", 513u, "%Unknown")))
            }.code)
            val map = sql.query("""
                SELECT e.value FROM SqlDomainModel d CROSS JOIN UNNEST(d.labels) e
                WHERE e.entry_key = 'Future(513)'
            """.trimIndent())
            assertEquals(SqlValue.Text("forward"), map.rows.single()[0])
        } finally { store.close() }
    }

}
