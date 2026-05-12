// Simplified from fwcd/kotlin-language-server shared module.
// The original uses Gradle/Maven/Shell resolvers with a database cache.
// KDA only needs this for launch mode classpath resolution, and its own
// ProjectClassesResolver handles the project-specific classpath.
package org.javacs.kt.classpath

import java.nio.file.Path

@Suppress("UNUSED_PARAMETER")
fun defaultClassPathResolver(workspaceRoots: Collection<Path>): ClassPathResolver =
    ClassPathResolver.empty
