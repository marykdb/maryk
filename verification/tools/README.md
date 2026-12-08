# Verification tools

## Regenerate the Unicode index tables

To regenerate the tables used by `Normalize`, download the
[Unicode 17.0.0 character database](https://www.unicode.org/Public/17.0.0/ucd/UCD.zip)
and run the generator from the repository root.

```sh
./gradlew :verification:tools:generateUnicodeIndexData \
  --args='"/path/to/UCD.zip" core/src/commonMain/kotlin/maryk/core/properties/definitions/index/UnicodeIndexData.kt'
```
