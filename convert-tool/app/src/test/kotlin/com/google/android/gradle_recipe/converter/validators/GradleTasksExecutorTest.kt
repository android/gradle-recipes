/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.android.gradle_recipe.converter.validators

import com.google.android.gradle_recipe.converter.context.Context
import com.google.android.gradle_recipe.converter.converters.FullAgpVersion
import com.google.android.gradle_recipe.converter.converters.ShortAgpVersion
import com.google.common.truth.Truth.assertThat
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GradleTasksExecutorTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun testCanonicalizeJavaHomeFollowsReleaseSymlink() {
        val realJdkDir = temporaryFolder.newFolder("real_jdk").toPath()
        val realReleaseFile = realJdkDir.resolve("release")
        realReleaseFile.writeText("JAVA_VERSION=\"17.0.10\"")

        val symlinkedJdkDir = temporaryFolder.newFolder("symlink_jdk").toPath()
        try {
            Files.createSymbolicLink(symlinkedJdkDir.resolve("release"), realReleaseFile)
        } catch (e: FileSystemException) {
            Assume.assumeNoException("Symlink creation requires elevated privileges on Windows", e)
        } catch (e: UnsupportedOperationException) {
            Assume.assumeNoException("Symlinks are not supported on this filesystem", e)
        }

        val canonical = GradleTasksExecutor.canonicalizeJavaHome(symlinkedJdkDir.toFile())
        assertThat(canonical.canonicalFile).isEqualTo(realJdkDir.toFile().canonicalFile)
    }

    @Test
    fun testCanonicalizeJavaHomeWithoutReleaseFileReturnsInput() {
        val jdkDir = temporaryFolder.newFolder("plain_jdk")
        val canonical = GradleTasksExecutor.canonicalizeJavaHome(jdkDir)
        assertThat(canonical).isEqualTo(jdkDir)
    }

    @Test
    fun testCloseCleansUpTempDirAndRestoresGradleUserHomeProperty() {
        val originalGradleUserHome = System.getProperty("gradle.user.home")
        try {
            val expectedPriorValue = temporaryFolder.newFolder("prior_gradle_home").absolutePath
            System.setProperty("gradle.user.home", expectedPriorValue)

            val projectDir = temporaryFolder.newFolder("project").toPath()
            lateinit var tempDir: Path
            lateinit var executorRef: GradleTasksExecutor
            GradleTasksExecutor(projectDir, createFakeContext(ci = true)).use { executor ->
                executorRef = executor
                tempDir = executor.tempDir
                assertThat(Files.exists(tempDir)).isTrue()
                assertThat(executor.gradleUserHome.exists()).isTrue()
                assertThat(System.getProperty("gradle.user.home")).isEmpty()
            }

            assertThat(System.getProperty("gradle.user.home")).isEqualTo(expectedPriorValue)
            assertThat(Files.exists(tempDir)).isFalse()

            // Verify close() is idempotent.
            executorRef.close()
            assertThat(System.getProperty("gradle.user.home")).isEqualTo(expectedPriorValue)
        } finally {
            restoreGradleUserHome(originalGradleUserHome)
        }
    }

    @Test
    fun testCloseClearsGradleUserHomePropertyWhenPreviouslyUnset() {
        val originalGradleUserHome = System.getProperty("gradle.user.home")
        try {
            System.clearProperty("gradle.user.home")

            val projectDir = temporaryFolder.newFolder("project_unset").toPath()
            lateinit var tempDir: Path
            GradleTasksExecutor(projectDir, createFakeContext(ci = true)).use { executor ->
                tempDir = executor.tempDir
                assertThat(Files.exists(tempDir)).isTrue()
                assertThat(System.getProperty("gradle.user.home")).isEmpty()
            }

            assertThat(System.getProperty("gradle.user.home")).isNull()
            assertThat(Files.exists(tempDir)).isFalse()
        } finally {
            restoreGradleUserHome(originalGradleUserHome)
        }
    }

    private fun restoreGradleUserHome(value: String?) {
        if (value == null) {
            System.clearProperty("gradle.user.home")
        } else {
            System.setProperty("gradle.user.home", value)
        }
    }

    @Test
    fun testBuildCiArgumentsOnlyPassesCliFlags() {
        val args = GradleTasksExecutor.buildCiArguments("/tmp/local_maven_repo")
        assertThat(args).containsExactly(
            "--info",
            "--stacktrace",
            "--offline",
            "-Dmaven.repo.local=/tmp/local_maven_repo",
        )
    }

    @Test
    fun testWriteCiGradlePropertiesPropagatesToCompositeBuilds() {
        val gradleUserHome = temporaryFolder.newFolder("gradle_user_home")
        val jdkDir = temporaryFolder.newFolder("jdk17")
        GradleTasksExecutor.writeCiGradleProperties(gradleUserHome, jdkDir)

        val propertiesText = gradleUserHome.resolve("gradle.properties").readText()
        assertThat(propertiesText)
            .contains("org.gradle.jvmargs=-Xmx1536m -XX:MaxMetaspaceSize=512m -Dfile.encoding=UTF-8")
        assertThat(propertiesText).contains("org.gradle.vfs.watch=false")
        assertThat(propertiesText).contains("org.gradle.workers.max=2")
        assertThat(propertiesText).contains("kotlin.compiler.execution.strategy=in-process")
        assertThat(propertiesText).contains("kotlin.incremental=false")
        assertThat(propertiesText).contains("org.gradle.java.installations.auto-detect=false")
        assertThat(propertiesText).contains("org.gradle.java.installations.auto-download=false")
        assertThat(propertiesText)
            .contains("org.gradle.java.installations.paths=${jdkDir.invariantSeparatorsPath}")
        assertThat(propertiesText).doesNotContain("org.gradle.caching=")
    }

    private fun createFakeContext(ci: Boolean): Context =
        object : Context {
            override val versionMappings: Map<ShortAgpVersion, Context.VersionInfo> = emptyMap()
            override val gradleResourceFolder: Path = temporaryFolder.root.toPath()
            override fun getPublishedAgp(agp: ShortAgpVersion): FullAgpVersion =
                FullAgpVersion.of("8.11.0")
            override val maxPublishedAgp: FullAgpVersion = FullAgpVersion.of("8.11.0")
            override fun getGradleVersion(agp: ShortAgpVersion): String? = "8.13"
            override fun getKotlinVersion(agp: ShortAgpVersion): String? = "2.2.10"
            override val ci: Boolean = ci
            override val repoLocation: String? = null
            override val gradlePath: String? = null
            override val javaHome: String? = null
            override val androidHome: String? = null
        }
}
