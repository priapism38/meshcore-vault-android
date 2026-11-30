package io.github.thatsfguy.meshcore.android

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Boundary pins complement the executable retry and cancellation tests. */
class StorageEntrypointWiringTest {
    private val sourceRoot = "src/main/kotlin/io/github/thatsfguy/meshcore/android/"
    private val activity = File(sourceRoot + "MainActivity.kt").readText()
    private val service = File(sourceRoot + "service/MeshCoreService.kt").readText()
    private val viewModel = File(sourceRoot + "ui/MeshCoreViewModel.kt").readText()

    @Test
    fun `entrypoints cannot resolve database keys or open storage on the main thread`() {
        for (source in listOf(activity, service, viewModel)) {
            assertFalse("runBlocking" in source)
            assertFalse("DatabaseKey.passphrase" in source)
            assertFalse("MeshCoreDatabase.get(" in source)
        }
        assertTrue("withContext(Dispatchers.IO) { MeshCoreDatabase.openEncrypted" in service)
    }

    @Test
    fun `normal UI and viewmodel require the validated database`() {
        val gate = activity.substringAfter("when (val current = storage)")
        assertTrue(gate.indexOf("is StorageOpenState.Ready") < gate.indexOf("MeshCoreViewModel(application, current.value)"))
        assertTrue("private val db: MeshCoreDatabase" in viewModel)
        assertTrue("check(db.isOpen)" in viewModel)
        assertTrue("Intent.ACTION_USER_PRESENT" in activity)
        assertTrue("Intent.ACTION_USER_UNLOCKED" in activity)
        assertTrue("override fun onResume()" in activity)
        assertTrue("Button(onClick = retry)" in activity)
    }

    @Test
    fun `binder and reconnect are withheld until the engine and repository exist`() {
        val opening = service.substringAfter("private fun openStorageAndStart()")
            .substringBefore("private fun initializeRuntime")
        assertTrue(opening.indexOf("MeshCoreDatabase.openEncrypted") < opening.indexOf("initializeRuntime(db)"))
        assertTrue(opening.indexOf("initializeRuntime(db)") < opening.indexOf("_readyService.value = this@MeshCoreService"))
        assertTrue(opening.indexOf("_readyService.value = this@MeshCoreService") < opening.indexOf("connect(memory)"))
        val binder = service.substringAfter("inner class LocalBinder").substringBefore("private val _readyService")
        assertFalse("val service: MeshCoreService" in binder)
        assertTrue("StateFlow<MeshCoreService?>" in binder)
        assertTrue("local.readyService" in viewModel)
        assertTrue("return if (isReady) START_STICKY else START_NOT_STICKY" in service)
    }

    @Test
    fun `destroy cancels startup and no raw engine logcat tee bypasses redaction`() {
        val cleanup = service.substringAfter("override fun onDestroy()").substringBefore("fun connect(")
        assertTrue("destroyed = true" in cleanup)
        assertTrue("_readyService.value = null" in cleanup)
        assertTrue("startupJob?.cancel()" in cleanup)
        assertTrue("scope.cancel()" in cleanup)
        assertFalse("android.util.Log" in service)
        assertFalse("MCH-Engine" in service)
    }
}
