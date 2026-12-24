package com.shilapi.xcertplay.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.Signature
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@Suppress("DEPRECATION")
class UpdateApkCheckTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val ours = Signature("0a0b")
    private val apk by lazy { File(context.cacheDir, "DiPlay.apk").apply { writeBytes(byteArrayOf(1)) } }

    @Before fun installVersionFive() {
        shadowOf(context.packageManager).getInternalMutablePackageInfo(context.packageName).apply {
            versionCode = 42005
            signatures = arrayOf(ours)
        }
    }

    private fun problem(name: String = context.packageName, code: Int = 42006, key: Signature? = ours): String? {
        shadowOf(context.packageManager).setPackageArchiveInfo(apk.path, PackageInfo().apply {
            packageName = name
            versionCode = code
            signatures = key?.let { arrayOf(it) }
        })
        return UpdateApkCheck.problem(context, apk)
    }

    @Test fun acceptsANewerBuildWithTheSameKey() = assertNull(problem())

    @Test fun refusesAnotherPackageAnotherKeyAndAnOlderOrEqualVersionCode() {
        assertEquals("a different app", problem(name = "com.example"))
        assertEquals("signed with a different key", problem(key = Signature("0c0d")))
        assertEquals("signed with a different key", problem(key = null))
        assertEquals("not newer than the installed version", problem(code = 42005))
        assertEquals("not newer than the installed version", problem(code = 42004))
    }

    @Test fun refusesAFileThatIsNotAnApp() = assertEquals("not an Android app", UpdateApkCheck.problem(context, apk))
}
