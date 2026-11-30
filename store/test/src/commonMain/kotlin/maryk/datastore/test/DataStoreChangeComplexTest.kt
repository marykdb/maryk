package maryk.datastore.test

import maryk.core.properties.enum.invoke
import maryk.core.properties.references.dsl.at
import maryk.core.properties.references.dsl.atType
import maryk.core.properties.types.Key
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.invoke
import maryk.core.query.changes.Change
import maryk.core.query.changes.Check
import maryk.core.query.changes.IncMapAddition
import maryk.core.query.changes.IncMapChange
import maryk.core.query.changes.IncMapKeyAdditions
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.statuses.ValidationFail
import maryk.datastore.shared.IsDataStore
import maryk.test.models.ComplexModel
import maryk.test.models.EmbeddedMarykModel
import maryk.test.models.MarykTypeEnum.T1
import maryk.test.models.MarykTypeEnum.T2
import maryk.test.models.MarykTypeEnum.T3
import kotlin.test.assertNotNull
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.expect

class DataStoreChangeComplexTest(
    val dataStore: IsDataStore
) : IsDataStoreTest {
    private val keys = mutableListOf<Key<ComplexModel>>()
    private val lastVersions = mutableListOf<ULong>()

    override val allTests = mapOf(
        "executeChangeDeleteMultiRequest" to ::executeChangeDeleteMultiRequest,
        "executeChangeDeleteMapRequest" to ::executeChangeDeleteMapRequest,
        "executeChangeDeleteMapValueRequest" to ::executeChangeDeleteMapValueRequest,
        "executeChangeDeleteMapSubValueRequest" to ::executeChangeDeleteMapSubValueRequest,
        "executeChangeDeleteMapTypedSubValueRequest" to ::executeChangeDeleteMapTypedSubValueRequest,
        "executeChangeChangeValueRequest" to ::executeChangeChangeValueRequest,
        "executeChangeInsertValueRequest" to ::executeChangeInsertValueRequest,
        "executeChangeChangeReplaceComplexValueRequest" to ::executeChangeChangeReplaceComplexValueRequest,
        "executeChangeIncMapRequest" to ::executeChangeIncMapRequest,
        "checksUseActiveSimpleType" to { assertChecksUseActiveSimpleType(dataStore) },
    )

    override suspend fun initData() {
        val addResponse = dataStore.execute(
            ComplexModel.add(
                ComplexModel.create {
                    multi with T3 {
                        value with "u3"
                        model with { value with "ue3" }
                    }
                    mapStringString with mapOf("a" to "b", "c" to "d")
                    incMap with mapOf(
                        1u to EmbeddedMarykModel.create { value with "o" },
                        2u to EmbeddedMarykModel.create { value with "p" },
                    )
                },
                ComplexModel.create {
                    multi with T1("value")
                    mapStringString with mapOf("a" to "b", "c" to "d")
                },
                ComplexModel.create {
                    mapStringString with mapOf("a" to "b", "c" to "d")
                    mapIntObject with mapOf(
                        1u to EmbeddedMarykModel.create { value with "v1" },
                        2u to EmbeddedMarykModel.create { value with "v2" },
                    )
                },
                ComplexModel.create {
                    mapStringString with mapOf("a" to "b", "c" to "d")
                    mapIntObject with mapOf(
                        1u to EmbeddedMarykModel.create {
                            value with "v1"
                            model with EmbeddedMarykModel.create { value with "sub" }
                        },
                        2u to EmbeddedMarykModel.create { value with "v2" }
                    )
                },
                ComplexModel.create {
                    mapStringString with mapOf("a" to "b", "c" to "d")
                    mapIntMulti with mapOf(
                        1u to T3  { value with "v1"; model with { value with "sub1"; model with { value with "sub2" } } },
                        2u to T1("string"),
                        3u to T3 { value with "v2"; model with { value with "2sub1"; model with { value with "2sub2" } } }
                    )
                },
                ComplexModel.create {
                    multi with T3 { value with "u3"; model with { value with "ue3" } }
                    mapStringString with mapOf("a" to "b", "c" to "d")
                    mapIntObject with mapOf(
                        1u to EmbeddedMarykModel.create { value with "v1" },
                        2u to EmbeddedMarykModel.create { value with "v2" },
                    )
                    mapIntMulti with mapOf(
                        1u to T3 { value with "v1"; model with { value with "sub1"; model with { value with "sub2" } } },
                        2u to T1("string"),
                        3u to T3 { value with "v2"; model with { value with "2sub1"; model with { value with "2sub2" } } }
                    )
                },
                ComplexModel.create {
                    mapIntObject with mapOf(
                        1u to EmbeddedMarykModel.create { value with "v1" },
                        2u to EmbeddedMarykModel.create { value with "v2" }
                    )
                },
                ComplexModel.create {
                    mapStringString with mapOf("a" to "b", "c" to "d")
                }
            )
        )

        addResponse.statuses.forEach { status ->
            val response = assertStatusIs<AddSuccess<ComplexModel>>(status)
            keys.add(response.key)
            lastVersions.add(response.version)
        }
    }

    override suspend fun resetData() {
        dataStore.execute(
            ComplexModel.delete(*keys.toTypedArray(), hardDelete = true)
        ).statuses.forEach {
            assertStatusIs<DeleteSuccess<*>>(it)
        }
        keys.clear()
        lastVersions.clear()
    }

    private suspend fun executeChangeDeleteMultiRequest() {
        val changeResponse = dataStore.execute(
            ComplexModel.change(
                keys[0].change(
                    Change(ComplexModel.ref { multi } with null)
                )
            )
        )

        expect(1) { changeResponse.statuses.size }
        changeResponse.statuses[0].let { status ->
            val success = assertStatusIs<ChangeSuccess<*>>(status)
            assertRecent(success.version, 7000uL)
        }

        val getResponse = dataStore.execute(
            ComplexModel.get(keys[0])
        )

        expect(1) { getResponse.values.size }

        assertNull(getResponse.values.first().values { multi })
    }

    private suspend fun executeChangeDeleteMapRequest() {
        val changeResponse = dataStore.execute(
            ComplexModel.change(
                keys[2].change(
                    Change(ComplexModel.ref { mapIntObject } with null)
                )
            )
        )

        expect(1) { changeResponse.statuses.size }
        changeResponse.statuses[0].let { status ->
            val success = assertStatusIs<ChangeSuccess<*>>(status)
            assertRecent(success.version, 7000uL)
        }

        val getResponse = dataStore.execute(
            ComplexModel.get(keys[2])
        )

        expect(1) { getResponse.values.size }
        assertNull(getResponse.values.first().values { mapIntObject })
    }

    private suspend fun executeChangeDeleteMapValueRequest() {
        val changeResponse = dataStore.execute(
            ComplexModel.change(
                keys[6].change(
                    Change(ComplexModel.ref { mapIntObject at 2u } with null)
                )
            )
        )

        expect(1) { changeResponse.statuses.size }
        changeResponse.statuses[0].let { status ->
            val success = assertStatusIs<ChangeSuccess<*>>(status)
            assertRecent(success.version, 7000uL)
        }

        val getResponse = dataStore.execute(
            ComplexModel.get(keys[6])
        )

        expect(1) { getResponse.values.size }
        getResponse.values.first().values { mapIntObject }.let { map ->
            assertNotNull(map)
            expect(1) { map.size }
            assertNull(map[2u])
        }
    }

    private suspend fun executeChangeDeleteMapSubValueRequest() {
        val changeResponse = dataStore.execute(
            ComplexModel.change(
                keys[3].change(
                    Change(ComplexModel.ref { mapIntObject.at(1u) { model } } with null)
                )
            )
        )

        expect(1) { changeResponse.statuses.size }
        changeResponse.statuses[0].let { status ->
            val success = assertStatusIs<ChangeSuccess<*>>(status)
            assertRecent(success.version, 7000uL)
        }

        val getResponse = dataStore.execute(
            ComplexModel.get(keys[3])
        )

        expect(1) { getResponse.values.size }
        getResponse.values.first().values { mapIntObject }.let {
            assertNotNull(it)
            expect(2) { it.size }
            expect(EmbeddedMarykModel.create { value with "v1" }) { it[1u] }
        }
    }

    private suspend fun executeChangeDeleteMapTypedSubValueRequest() {
        val changeResponse = dataStore.execute(
            ComplexModel.change(
                keys[4].change(
                    Change(
                        ComplexModel.ref {
                            mapIntMulti.at(1u) { atType(T3) { model { model } } }
                        } with null,
                        ComplexModel.ref { mapIntMulti.at(3u) { atType(T3) { model } } } with null
                    )
                )
            )
        )

        expect(1) { changeResponse.statuses.size }
        changeResponse.statuses[0].let { status ->
            val success = assertStatusIs<ChangeSuccess<*>>(status)
            assertRecent(success.version, 7000uL)
        }

        val getResponse = dataStore.execute(
            ComplexModel.get(keys[4])
        )

        expect(1) { getResponse.values.size }
        getResponse.values.first().values { mapIntMulti }.let { mapIntMulti ->
            assertNotNull(mapIntMulti)
            expect(3) { mapIntMulti.size }
            expect(T3 { value with "v1"; model with { value with "sub1" } }) {
                mapIntMulti[1u] as TypedValue<*, *>
            }
            expect(T3 { value with "v2" }) {
                mapIntMulti[3u] as TypedValue<*, *>
            }
        }
    }

    private suspend fun executeChangeChangeValueRequest() {
        val changeResponse = dataStore.execute(
            ComplexModel.change(
                keys[5].change(
                    Change(
                        ComplexModel.ref {
                            mapIntMulti.at(1u) { atType(T3) { model { model { value } } } }
                        } with "changed",
                        ComplexModel.ref { mapIntObject.at(1u) { value } } with "mapIntObjectChanged",
                        ComplexModel.ref { multi.withType(T3) { model { value } } } with "multi sub changed"
                    )
                )
            )
        )

        expect(1) { changeResponse.statuses.size }
        changeResponse.statuses[0].let { status ->
            val success = assertStatusIs<ChangeSuccess<*>>(status)
            assertRecent(success.version, 7000uL)
        }

        val getResponse = dataStore.execute(
            ComplexModel.get(keys[5])
        )

        expect(1) { getResponse.values.size }
        getResponse.values.first().let { valuesWithMetaData ->
            valuesWithMetaData.values { mapIntMulti }.let { mapIntMulti ->
                assertNotNull(mapIntMulti)
                expect(3) { mapIntMulti.size }
                expect(
                    T3 {
                        value with "v1"
                        model with {
                            value with "sub1"
                            model with {
                                value with "changed"
                            }
                        }
                    }
                ) { mapIntMulti[1u] as TypedValue<*, *> }
            }

            valuesWithMetaData.values { mapIntObject }.let { mapIntObject ->
                assertNotNull(mapIntObject)
                expect(2) { mapIntObject.size }
                expect(EmbeddedMarykModel.create { value with "mapIntObjectChanged" }) { mapIntObject[1u] }
            }

            expect(T3 {
                value with "u3"
                model with { value with "multi sub changed" }
            }) {
                valuesWithMetaData.values { multi } as TypedValue<*, *>
            }
        }
    }

    private suspend fun executeChangeInsertValueRequest() {
        val changeResponse = dataStore.execute(
            ComplexModel.change(
                keys[7].change(
                    Change(
                        ComplexModel.ref { mapIntObject at 5u } with EmbeddedMarykModel.create { value with "v5" },
                    )
                )
            )
        )

        expect(1) { changeResponse.statuses.size }
        changeResponse.statuses[0].let { status ->
            val success = assertStatusIs<ChangeSuccess<*>>(status)
            assertRecent(success.version, 7000uL)
        }

        val getResponse = dataStore.execute(
            ComplexModel.get(keys[7])
        )

        expect(1) { getResponse.values.size }
        getResponse.values.first().let { valuesWithMetaData ->
            valuesWithMetaData.values { mapIntObject }.let { mapIntObject ->
                assertNotNull(mapIntObject)
                expect(1) { mapIntObject.size }
                expect(EmbeddedMarykModel.create { value with "v5" }) { mapIntObject[5u] }
            }
        }
    }

    private suspend fun executeChangeChangeReplaceComplexValueRequest() {
        val newMultiValue = T3 {
            value with "a5"
            model with { value with "ae5" }
        }
        val newMapStringString = mapOf("e" to "f", "g" to "h")
        val newMapIntObject = mapOf(
            4u to EmbeddedMarykModel.create { value with "v100" },
            8u to EmbeddedMarykModel.create { value with "v200" },
        )
        val newMapIntMulti = mapOf(
            5u to T3 {
                value with "v101"
                model with {
                    value with "suba1"
                    model with {
                        value with "suba2"
                    }
                }
            },
            10u to T1("new"),
            3u to T3 {
                value with "v222"
                model with {
                    value with "2asub1"
                    model with {
                        value with "2asub2"
                    }
                }
            }
        )

        val changeResponse = dataStore.execute(
            ComplexModel.change(
                keys[5].change(
                    Change(
                        ComplexModel.ref { multi } with newMultiValue,
                        ComplexModel.ref { mapStringString } with newMapStringString,
                        ComplexModel.ref { mapIntObject } with newMapIntObject,
                        ComplexModel.ref { mapIntMulti } with newMapIntMulti
                    )
                )
            )
        )

        expect(1) { changeResponse.statuses.size }
        changeResponse.statuses[0].let { status ->
            val success = assertStatusIs<ChangeSuccess<*>>(status)
            assertRecent(success.version, 7000uL)
        }

        val getResponse = dataStore.execute(
            ComplexModel.get(keys[5])
        )

        expect(1) { getResponse.values.size }
        getResponse.values.first().let { valuesWithMetaData ->
            expect(newMultiValue) { valuesWithMetaData.values { multi } as TypedValue<*, *> }
            expect(newMapStringString) { valuesWithMetaData.values { mapStringString } }
            expect(newMapIntObject) { valuesWithMetaData.values { mapIntObject } }
            expect(newMapIntMulti) { valuesWithMetaData.values { mapIntMulti } }
        }
    }

    private suspend fun executeChangeIncMapRequest() {
        val changeResponse = dataStore.execute(
            ComplexModel.change(
                keys[0].change(
                    Change(
                        ComplexModel.ref { incMap.at(1u) } with EmbeddedMarykModel.create { value with "n" }
                    ),
                    Change(
                        ComplexModel.ref { incMap.at(2u) } with null
                    ),
                    IncMapChange(
                        ComplexModel.ref { incMap }.change(
                            addValues = listOf(
                                EmbeddedMarykModel.create { value with "q" },
                                EmbeddedMarykModel.create { value with "r" }
                            )
                        )
                    )
                )
            )
        )

        expect(1) { changeResponse.statuses.size }
        changeResponse.statuses[0].let { status ->
            assertStatusIs<ChangeSuccess<*>>(status).apply {
                expect(
                    listOf(
                        IncMapAddition(
                            IncMapKeyAdditions(
                                ComplexModel.ref { incMap },
                                listOf(3u, 4u),
                                listOf(
                                    EmbeddedMarykModel.create { value with "q" },
                                    EmbeddedMarykModel.create { value with "r" }
                                )
                            )
                        )
                    )
                ) { changes }
                assertRecent(version, 7000uL)
            }
        }

        val getResponse = dataStore.execute(
            ComplexModel.get(keys[0])
        )

        expect(1) { getResponse.values.size }
        expect(
            mapOf(
                1u to EmbeddedMarykModel.create { value with "n" },
                3u to EmbeddedMarykModel.create { value with "q" },
                4u to EmbeddedMarykModel.create { value with "r" }
            )
        ) { getResponse.values.first().values { incMap } }
    }
}

/** Typed checks use the active scalar payload in each row's staged state. */
suspend fun assertChecksUseActiveSimpleType(store: IsDataStore) {
    val number = ComplexModel.ref { multi simpleAtType T2 }
    val added = store.execute(ComplexModel.add(
        ComplexModel.create { multi with T2(6) },
        ComplexModel.create { multi with T2(9) },
        ComplexModel.create { multi with T1("sibling") },
    )).statuses.map { assertStatusIs<AddSuccess<ComplexModel>>(it).key }
    val (match, mismatch, inactive) = added
    try {
        val before = store.execute(ComplexModel.get(mismatch, inactive)).values
        val checks = store.execute(ComplexModel.change(
            match.change(Check(number with 6)),
            mismatch.change(Check(number with 6)),
            inactive.change(Check(number with 6)),
        )).statuses
        assertEquals(3, checks.size)
        assertStatusIs<ChangeSuccess<ComplexModel>>(checks[0])
        assertStatusIs<ValidationFail<ComplexModel>>(checks[1])
        assertStatusIs<ValidationFail<ComplexModel>>(checks[2])
        assertEquals(before, store.execute(ComplexModel.get(mismatch, inactive)).values)

        val changed = store.execute(ComplexModel.change(
            match.change(Change(ComplexModel.multi.ref() with T2(7)), Check(number with 7)),
        )).statuses.single()
        assertStatusIs<ChangeSuccess<ComplexModel>>(changed)
        val committed = store.execute(ComplexModel.get(match)).values.single()
        assertEquals(7, committed.values[number])

        val rejected = store.execute(ComplexModel.change(
            match.change(
                Change(ComplexModel.multi.ref() with T3 { value with "nested" }),
                Check(number with 7),
            ),
        )).statuses.single()
        assertStatusIs<ValidationFail<ComplexModel>>(rejected)
        assertEquals(committed, store.execute(ComplexModel.get(match)).values.single())
    } finally {
        store.execute(ComplexModel.delete(*added.toTypedArray(), hardDelete = true)).statuses.forEach {
            assertStatusIs<DeleteSuccess<ComplexModel>>(it)
        }
    }
}
