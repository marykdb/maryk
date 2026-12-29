package maryk

import maryk.string as dtoString
import maryk.core.models.ObjectDataModel
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.nullable
import maryk.refs.bind
import kotlinx.serialization.json.Json
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Key
import maryk.core.values.div
import kotlin.test.*

private object RoleRoot : RootDataModel<RoleRoot>() {
    val title by string(1u)
}

private object OptionalRoleKey : MarykReference<RoleRoot>(required = false, target = { RoleRoot })
private object RequiredRoleKey : MarykReference<RoleRoot>(target = { RoleRoot })

@Serializable
private data class Assignment(
    @Serializable(with = RequiredRoleKey::class) val role: Key<RoleRoot>,
    @Serializable(with = OptionalRoleKey::class) val substitute: Key<RoleRoot>? = null
) {
    object Storage : ObjectDataModel<Assignment, Storage>(mappedLayout("Assignment")) {
        val role by embed(index = 1u, getter = Assignment::role)
        val substitute by embed(index = 2u, getter = Assignment::substitute)
    }
}

@Serializable
private data class LegacyAssignment(val role: String) {
    object Storage : ObjectDataModel<LegacyAssignment, Storage>(mappedLayout("LegacyAssignment")) {
        val role by dtoString(index = 1u, getter = LegacyAssignment::role)
    }
}

private object Assignments : ObjectDataModel<Assignment, Assignments>(mappedLayout()) {
    val role by reference(1u, RequiredRoleKey, Assignment::role)
    val substitute by reference(2u, OptionalRoleKey.nullable, Assignment::substitute)
}

class ReferencePropertyTest {
    @Test
    fun directPropertiesUseTheActualKeySerializers() {
        val key = RoleRoot.key(ByteArray(RoleRoot.Meta.keyByteSize) { it.toByte() })
        val mapping = Assignments.mapping()
        val role = mapping.bind(Assignments.role)
        val substitute = mapping.bind(Assignments.substitute)
        val row = mapping.encode(Assignment(key, key))
        assertEquals(key, role.from(row))
        assertEquals(key, substitute.from(row))
        assertNull(substitute.from(mapping.encode(Assignment(key))))
    }

    @Test
    fun aTypedKeyRemainsANativeReferenceInAPartialSelection() {
        val key = RoleRoot.key(ByteArray(RoleRoot.Meta.keyByteSize) { it.toByte() })
        val mapping = Assignment.Storage.mapping()
        val entry = Assignment(key, key)
        val values = mapping.encode(entry)
        val role = mapping.model.ref { referenceProperty(Assignment::role) }
        val partial = values.copyWithValue(1u, Unit)
        val selected: Key<RoleRoot>? = partial / { referenceProperty(Assignment::substitute) }
        assertEquals(key, selected)
        assertEquals(key, values[role])
        assertSame(RoleRoot, mapping.model.referenceProperty(Assignment::role).definition.dataModel)
        assertFalse(mapping.model.referenceProperty(Assignment::substitute).required)
        assertEquals(entry, mapping.decode(values))
        val single = Assignment(key)
        assertEquals(single, mapping.decode(mapping.encode(single)))
        assertEquals(entry, Json.decodeFromString<Assignment>(Json.encodeToString(entry)))
        val legacy = LegacyAssignment.Storage.mapping(referenceStorage { RoleRoot }.on(LegacyAssignment::role))
        val old = LegacyAssignment(key.toString())
        assertEquals(legacy.encode(old).original(1u), values.original(1u))
        assertEquals(old, legacy.decode(legacy.encode(old)))
        assertEquals(old, legacy.model.decode(legacy.model.encode(old)))
        assertEquals(entry, mapping.model.decode(values))
        assertEquals(Json.encodeToString(old), Json.encodeToString(single))
    }
}
