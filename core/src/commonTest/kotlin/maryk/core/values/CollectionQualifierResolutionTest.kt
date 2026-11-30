package maryk.core.values

import kotlinx.datetime.LocalTime
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.GeoPointDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.TimeDefinition
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.set
import maryk.core.properties.types.GeoPoint
import maryk.core.query.filters.Exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CollectionQualifierResolutionTest {
    @Test
    fun referencesResolveTheSameIdentityAsStoredQualifiers() {
        val model = QualifierResolutionRecord
        val point = GeoPoint(52.064893567, 5.130968379)
        val storedPoint = GeoPoint(point.latitudeAsInt(), point.longitudeAsInt())
        val time = LocalTime(1, 2, 3, 987654321)
        val storedTime = LocalTime(1, 2, 3)
        val values = model.create {
            points with mapOf(storedPoint to "row")
            times with setOf(storedTime)
        }
        val entry = model.points.at(point).ref(null)
        val key = model.points.definition.keyRef(point, model.points.ref())
        val member = model.times.item(time).ref(null)

        assertEquals("row", values[entry])
        assertEquals(storedPoint, values[key])
        assertEquals(storedTime, values[member])
        for (ref in listOf(entry, key, member)) assertTrue(values.matches(Exists(listOf(ref))), ref.completeName)
        assertFalse(values.matches(Exists(model.times.item(LocalTime(1, 2, 4)).ref(null))))
    }
}

private object QualifierResolutionRecord : RootDataModel<QualifierResolutionRecord>() {
    val points by map(1u, keyDefinition = GeoPointDefinition(), valueDefinition = StringDefinition())
    val times by set(2u, valueDefinition = TimeDefinition())
}
