package maryk

import maryk.contract.recordSchema
import maryk.contract.schemaTypeScript

/** Structural type for the named JSON emitted by this mapping, including explicit nulls. */
fun DataModel<*>.typeScript(exportName: String): String {
    require(Regex("[A-Za-z_][A-Za-z0-9_]*").matches(exportName))
    return "export type $exportName = " + schemaTypeScript(recordSchema(this)) + ";"
}
