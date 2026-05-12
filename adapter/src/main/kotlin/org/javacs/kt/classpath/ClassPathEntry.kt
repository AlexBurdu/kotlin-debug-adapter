// Inlined from fwcd/kotlin-language-server shared module
package org.javacs.kt.classpath

import java.nio.file.Path

data class ClassPathEntry(
    val compiledJar: Path,
    val sourceJar: Path? = null
)
