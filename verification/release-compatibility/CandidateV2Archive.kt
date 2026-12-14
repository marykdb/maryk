package maryk.datastore.remote

import kotlinx.coroutines.runBlocking
import maryk.datastore.shared.StateArchiveFormat
import maryk.datastore.shared.StateBackupArchiveWriter
import java.io.File

/** Only the candidate knows how to select a format for an older reader. */
fun main(args: Array<String>) = runBlocking {
    writePortableArchive(File(args.single())) { models, output ->
        StateBackupArchiveWriter(models, { output.write(it) }, { output.flush() }, format = StateArchiveFormat.V2)
    }
}
