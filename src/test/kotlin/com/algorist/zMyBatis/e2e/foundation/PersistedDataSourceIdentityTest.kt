package com.algorist.zMyBatis.e2e.foundation

import java.nio.file.Files
import java.nio.file.Path
import org.junit.Test

class PersistedDataSourceIdentityTest {
    private fun withFile(action: (Path) -> Unit) {
        val dir = Files.createTempDirectory("datasource-identity-test")
        val file = dir.resolve("dataSources.xml")
        try { action(file) } finally { Files.deleteIfExists(file); Files.delete(dir) }
    }

    private fun record(name: String, uuid: String, driver: String = "driver") =
        """<data-source name="$name" uuid="$uuid"><driver-ref>$driver</driver-ref></data-source>"""

    private fun write(file: Path, vararg sources: String) {
        Files.writeString(file, "<project><component>${sources.joinToString("")}</component></project>")
    }

    @Test fun missingFileAndPendingSecondSaveDoNotFailPrematurely() = withFile { file ->
        check(!isPersistedDataSourceReady(file, "driver", "second", "two"))
        write(file, record("first", "one"))
        check(isPersistedDataSourceReady(file, "driver", "first", "one"))
        check(!isPersistedDataSourceReady(file, "driver", "second", "two"))
        write(file, record("first", "one"), record("second", "two"))
        check(isPersistedDataSourceReady(file, "driver", "second", "two"))
        check(isPersistedDataSourceReady(file, "driver", "first", "one"))
    }

    @Test fun wrongUuidDriverAndMissingUuidFailImmediately() = withFile { file ->
        for (entry in listOf(record("second", "wrong"), record("second", "two", "wrong"), record("second", ""))) {
            write(file, entry)
            check(runCatching { isPersistedDataSourceReady(file, "driver", "second", "two") }.exceptionOrNull() is IllegalStateException)
        }
    }

    @Test fun duplicateNameAndDriverRefFailImmediately() = withFile { file ->
        write(file, record("second", "two"), record("second", "two"))
        check(runCatching { isPersistedDataSourceReady(file, "driver", "second", "two") }.isFailure)
        write(file, record("second", "two").replace("</data-source>", "<driver-ref>driver</driver-ref></data-source>"))
        check(runCatching { isPersistedDataSourceReady(file, "driver", "second", "two") }.isFailure)
    }

    @Test fun malformedXmlAndDoctypeAreNotTreatedAsPendingSave() = withFile { file ->
        for (content in listOf("<project>", "<!DOCTYPE project [<!ENTITY x SYSTEM 'file:///nonexistent'>]><project>&x;</project>")) {
            Files.writeString(file, content)
            check(runCatching { isPersistedDataSourceReady(file, "driver", "second", "two") }.isFailure)
        }
    }
}
