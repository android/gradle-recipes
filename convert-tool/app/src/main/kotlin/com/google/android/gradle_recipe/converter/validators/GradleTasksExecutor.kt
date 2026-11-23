/*
 * Copyright 2022 Google, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.android.gradle_recipe.converter.validators

import com.google.android.gradle_recipe.converter.context.Context
import com.google.common.annotations.VisibleForTesting
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.createTempDirectory
import org.gradle.tooling.BuildException
import org.gradle.tooling.GradleConnector
import org.gradle.tooling.internal.consumer.DefaultGradleConnector

private const val GRADLE_DAEMON_IDLE_TIME_SECONDS = 10

/**
 * Executes Gradle tasks via GradleConnector API
 *
 * If [context].ci is true, temporary directories are used for Gradle and Android user homes, and
 * some arguments and environment variables are set to allow the Gradle invocation to work on CI.
 */
class GradleTasksExecutor(
    projectDir: Path,
    private val context: Context,
) : Closeable {
    private val connector: GradleConnector = GradleConnector.newConnector()
    @VisibleForTesting val tempDir: Path = createTempDirectory()
    @VisibleForTesting val gradleUserHome: File = tempDir.resolve("gradle_user_home").toFile()
    private val previousGradleUserHome: String? = System.getProperty("gradle.user.home")
    private val closed = AtomicBoolean(false)
    private val shutdownHook = Thread { cleanup() }

    init {
        Runtime.getRuntime().addShutdownHook(shutdownHook)
        connector.forProjectDirectory(projectDir.toFile())
        if (context.ci) {
            (connector as DefaultGradleConnector).daemonMaxIdleTime(
                GRADLE_DAEMON_IDLE_TIME_SECONDS,
                TimeUnit.SECONDS,
            )
            connector.useGradleUserHomeDir(gradleUserHome.also { it.mkdirs() })
            // Workaround for issue https://github.com/gradle/gradle/issues/5188
            System.setProperty("gradle.user.home", "")
        }
    }

    fun executeTasks(tasks: List<String>) {
        val stderrFile = tempDir.resolve("stderr.txt").toFile()
        val stdoutFile = tempDir.resolve("stdout.txt").toFile()
        try {
            if (context.ci) {
                // Workaround for issue https://github.com/gradle/gradle/issues/5188
                System.setProperty("gradle.user.home", "")
            }
            BufferedOutputStream(FileOutputStream(stderrFile)).use { stderr ->
                BufferedOutputStream(FileOutputStream(stdoutFile)).use { stdout ->
                    println("Executing tasks: $tasks")
                    connector.connect().use { connection ->
                        val build: org.gradle.tooling.BuildLauncher = connection.newBuild()
                        context.repoLocation?.let {
                            build.addArguments("-PinjectedMavenRepo=$it")
                        }
                        val canonicalJavaHome = context.javaHome?.let { canonicalizeJavaHome(File(it)) }
                        canonicalJavaHome?.let {
                            build.setJavaHome(it)
                            build.addArguments(
                                "-Dorg.gradle.java.installations.paths=${it.absolutePath}"
                            )
                        }
                        val environmentVariables = mutableMapOf<String, String>()
                        context.androidHome?.let {
                            environmentVariables["ANDROID_HOME"] = it
                        }
                        if (context.ci) {
                            environmentVariables["ANDROID_USER_HOME"] =
                                tempDir.resolve("android_user_home")
                                    .toFile()
                                    .also { it.mkdirs() }
                                    .absolutePath
                            System.getenv("SystemRoot")?.let {
                                environmentVariables["SystemRoot"] = it
                            }
                            System.getenv("TEMP")?.let {
                                environmentVariables["TEMP"] = it
                            }
                            System.getenv("TMP")?.let {
                                environmentVariables["TMP"] = it
                            }
                            val localMavenRepo =
                                tempDir.resolve("local_maven_repo")
                                    .toFile()
                                    .also { it.mkdirs() }
                                    .absolutePath
                            build.addArguments(
                                "--info",
                                "--stacktrace",
                                "--offline",
                                "--no-watch-fs",
                                "-Dmaven.repo.local=${localMavenRepo}",
                                "-Dorg.gradle.java.installations.auto-detect=false",
                                "-Dorg.gradle.java.installations.auto-download=false",
                            )
                            build.setStandardError(stderr)
                            build.setStandardOutput(stdout)
                        }
                        build.setEnvironmentVariables(environmentVariables)
                        build.forTasks(*tasks.toTypedArray()).run()
                    }
                }
            }
        } catch (e: BuildException) {
            if (context.ci) {
                System.err.println("=================== Stderr ===================")
                System.err.println(stderrFile.readText())
                System.err.println("=================== Stdout ===================")
                System.err.println(stdoutFile.readText())
                System.err.println("==============================================")
                System.err.println("=============== End last build ===============")
                System.err.println("==============================================")
            }
            throw e
        }
    }

    override fun close() {
        cleanup(removeShutdownHook = true)
    }

    private fun cleanup(removeShutdownHook: Boolean = false) {
        if (!closed.compareAndSet(false, true)) return
        if (removeShutdownHook) {
            runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
        }
        if (context.ci) {
            try {
                if (gradleUserHome.exists()) {
                    // Shut down the daemon so it doesn't hold the lock on any of the files.
                    // Because this circumvents the connector we must set gradle.user.home for it to work.
                    System.setProperty("gradle.user.home", gradleUserHome.absolutePath)
                    runCatching { DefaultGradleConnector.close() }
                }
            } finally {
                restoreGradleUserHomeProperty()
            }
        }
        runCatching { tempDir.toFile().deleteRecursively() }
    }

    private fun restoreGradleUserHomeProperty() {
        if (previousGradleUserHome == null) {
            System.clearProperty("gradle.user.home")
        } else {
            System.setProperty("gradle.user.home", previousGradleUserHome)
        }
    }

    companion object {
        @VisibleForTesting
        fun canonicalizeJavaHome(javaHome: File): File {
            // Bazel uses a symlink tree of files; follow a known file back to the real location.
            val releaseFile = javaHome.toPath().resolve("release")
            return if (Files.exists(releaseFile)) {
                releaseFile.toRealPath().parent.toFile()
            } else {
                javaHome
            }
        }
    }
}
