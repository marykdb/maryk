package maryk.file

import kotlin.test.Test
import kotlin.test.assertEquals

class PortableSha256Test {
    @Test
    fun managedExportChecksumsMatchIndependentVectorsAcrossBlockBoundaries() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            PortableSha256().also { it.update("abc".encodeToByteArray()) }.finish().toHexString(),
        )
        val vectors = listOf(
            0 to "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            1 to "e7cf46a078fed4fafd0b5e3aff144802b853f8ae459a4f0c14add3314b7cc3a6",
            55 to "2900465fcb533e05a158fd2b3be0e5e3b03740d83060aa3580e0d98a96bf2384",
            56 to "31454ff48ef36af2f08fd511bdc37d9d5855ac23e992e5ff5445cb6b7674a674",
            63 to "5f6401b96532c36de4e65beec0409b69b1d181864c8009b7a04f43e5d56350d1",
            64 to "94eb5de4943613fd048dc93393ab06877405faa39c11f53e9386083339833e7e",
            65 to "fc518669b6eb4b4dd91827ecacef86689c725bd5bab888fd3b26dbb196eec954",
            127 to "0fe729ff19257bd6fec853acc2ea355f6b34b58e6c0f684c3e188fcdfcd9baae",
            128 to "0aedd4856f8eba0963627336ad5144a9a7dbe12498e6066f0165fc97d8ddee4c",
            129 to "4f1757ae4bffbae86d775b831765b75af154d52f7deaa46dd378051a2d3ad57f",
            1_000_000 to "047207f05c235c6490b408242a86a6f1d4c03d0e754902bd13efeb29f7f08a66",
        )
        for ((size, expected) in vectors) {
            val bytes = ByteArray(size) { ((it * 37 + 11) and 255).toByte() }
            assertEquals(expected, sha256Hex(bytes), "platform checksum of $size bytes")
            val chunkSizes = if (size < 1_000_000) listOf(1, 7, 64, 65) else listOf(1024, 65_536)
            for (chunkSize in chunkSizes) {
                val digest = PortableSha256()
                var offset = 0
                while (offset < bytes.size) {
                    val end = minOf(offset + chunkSize, bytes.size)
                    digest.update(bytes.copyOfRange(offset, end))
                    offset = end
                }
                assertEquals(expected, digest.finish().toHexString(), "portable checksum of $size bytes in $chunkSize byte chunks")
            }
        }
    }
}
