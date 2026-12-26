package se.haya.skk.sync

import android.content.Context
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.haya.skk.dictionary.DictionaryManager
import se.haya.skk.dictionary.DeltaJoin
import se.haya.skk.core.sync.delta.Membership
import se.haya.skk.core.sync.delta.ReplicaState
import se.haya.skk.core.sync.rows.RowEpochs
import se.haya.skk.core.dictionary.SkkDictionaryCandidate
import se.haya.skk.sync.shared.V2Writer
import se.haya.skk.sync.transfer.V2Transfer
import se.haya.skk.dictionary.SQLiteDictionaryRepository
import se.haya.skk.sync.drive.DriveAccess
import se.haya.skk.sync.drive.DriveAuthException
import se.haya.skk.sync.drive.DriveDataException
import se.haya.skk.sync.shared.V2File
import se.haya.skk.sync.shared.V2Reader
import se.haya.skk.sync.shared.validateV2Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class DeltaSessionTest {
    private val context = RuntimeEnvironment.getApplication()
    private val prefs = context.getSharedPreferences("sync_scheduler_v2", Context.MODE_PRIVATE)
    private val name = randomId() + ".db"
    private val direct = Executor { it.run() }
    private val db = SQLiteDictionaryRepository(context, name)
    private val manager = DictionaryManager(db, direct, direct)
    private val lock = SyncSetup()
    private val files = mutableListOf<V2File>()

    private val content = mutableMapOf<String, ByteArray>()

    private fun setup(account: String) = DeltaOnboarding(context, manager, prefs, lock,
        checkNotNull(lock.begin(account) { false })) { check ->
        object : V2Reader {
            override fun listNames() = files.asSequence().also { check() }
            override fun listV2Files() = validateV2Files(listNames())
            override fun read(id: String, maxBytes: Int): ByteArray = content.getValue(id)
        }
    }

    @After fun close() {
        manager.close()
        context.deleteDatabase(name)
    }

    @Test fun interruptedBootstrapKeepsIdentityForConfirmedAccountOnly() {
        prefs.edit().putString("dataset", "group").putString("actor", "device")
            .putString("binding", bindingFor("A", "group")).putBoolean("creating", true).commit()
        val original = setup("A")
        val preview = original.preview()
        assertEquals("device", preview.actor)
        assertEquals("group", preview.datasetId)
        assertNull(preview.setup.shared)
        original.verify(preview, false)
        val other = setup("B").preview()
        assertNotEquals(preview.actor, other.actor)
        assertNotEquals(preview.datasetId, other.datasetId)
        assertThrows(DriveAuthException::class.java) { original.verify(preview, false) }
        assertNull(DriveAccess(context).v2.current())
    }

    private fun confirm(account: String): SyncPreview {
        val view = setup(account).preview()
        val preview = SyncPreview(account, view.setup, view.linked, view.actor, view.replaceRequired, view.datasetId,
            checkNotNull(SyncScheduler.beginSetup(context, account)), view.partial)
        manager.withSync { SyncScheduler.commitSetup(context, manager, preview, false) }
        return preview
    }

    private fun stopBeforePause() {
        prefs.edit().remove("generation").commit()
        DriveAccess(context).v2.disable()
    }

    private fun initialize(view: SyncPreview) = manager.deltaStore(bindingFor(view.account, view.datasetId), view.actor)
        .also { store ->
            assertTrue(store.checkpoint(store.beginStage(), ReplicaState(Membership(emptySet())), RowEpochs(),
                view.setup.local.settings, DeltaJoin(false, view.setup.local.revision, switchBinding = true)))
        }

    @Test fun interruptedMemberUploadSurvivesAnotherAccountConfirmation() {
        val a = confirm("A")
        val store = initialize(a)
        db.promotePersonalCandidate("かな", SkkDictionaryCandidate("仮名"))
        val frozen = checkNotNull(store.freeze(a.setup.local.settings))
        val drive = object : V2Writer {
            override fun listNames() = files.asSequence()
            override fun listV2Files() = validateV2Files(listNames())
            override fun read(id: String, maxBytes: Int) = content[id]
            override fun create(name: String, bytes: ByteArray): String {
                content["member"] = bytes
                files.add(V2File("member", name))
                return "member"
            }
            override fun delete(id: String) = error("削除は不要です")
        }
        V2Transfer(drive).member(a.datasetId, a.actor, "A", 1)
        val member = files.single()
        files.clear()
        stopBeforePause()
        confirm("B")
        stopBeforePause()
        files.add(member)
        val resumed = confirm("A")
        val session = DeltaSession(context, manager, prefs, lock, SyncNetwork(context), checkNotNull(SyncScheduler.generation(context)))
        assertEquals(Participation.PENDING, session.participation())
        assertTrue(resumed.linked)
        assertEquals(a.datasetId, resumed.datasetId)
        assertEquals(a.actor, resumed.actor)
        assertEquals(frozen, store.frozen())
        assertFalse(store.observe(Membership(setOf(a.actor))))
        store.resume()
        assertTrue(store.observe(Membership(setOf(a.actor))))
        assertEquals(frozen, store.frozen())
    }

    @Test fun removalRequiresAnInitializedReplicaForTheCurrentAccount() {
        val a = confirm("A")
        val generation = checkNotNull(SyncScheduler.generation(context))
        val session = DeltaSession(context, manager, prefs, lock, SyncNetwork(context), generation)
        assertEquals(Participation.PENDING, session.participation())
        val store = initialize(a)
        assertEquals(Participation.PENDING, session.participation())
        prefs.edit().also(session::recordSuccess).commit()
        assertEquals(Participation.ACTIVE, session.participation())
        assertFalse(store.observe(Membership(setOf(a.actor), mapOf(a.actor to 0L))))
        assertEquals(Participation.BLOCKED, session.participation())
        assertEquals(0L, store.displayMembership()!!.cuts[a.actor])
        stopBeforePause()
        confirm("B")
        val b = DeltaSession(context, manager, prefs, lock, SyncNetwork(context), checkNotNull(SyncScheduler.generation(context)))
        assertEquals(Participation.PENDING, b.participation())
    }

    @Test fun confirmationRepairsInterruptedPauseBeforeSwitchingDictionary() {
        val a = confirm("A")
        val old = initialize(a)
        stopBeforePause()
        val b = confirm("B")
        assertFalse(old.observe(Membership(setOf(a.actor))))
        assertNotNull(initialize(b).state())
        assertNull(old.state())
    }

    @Test fun legacyFileAppearingAfterPreviewPreventsConfirmation() {
        val session = setup("A")
        val preview = session.preview()
        files.add(V2File("old", "legacy"))
        assertThrows(DriveDataException::class.java) { session.verify(preview, false) }
        assertFalse(SyncScheduler.isEnabled(context))
    }

    @Test fun changedDatasetOrConsentInvalidatesExistingSessionBeforeAuthorization() {
        val access = DriveAccess(context)
        val consent = access.v2.enable("A", "dataset")
        prefs.edit().putString("generation", consent.generation).putString("actor", "device")
            .putString("binding", bindingFor("A", "dataset")).commit()
        val session = DeltaSession(context, manager, prefs, lock, SyncNetwork(context), consent.generation)
        session.checkCurrent()
        prefs.edit().putString("binding", bindingFor("A", "other")).commit()
        assertThrows(DriveAuthException::class.java) { session.sync() }
        prefs.edit().putString("binding", bindingFor("A", "dataset")).commit()
        access.v2.disable()
        access.v2.enable("A", "dataset")
        assertThrows(DriveAuthException::class.java) { session.sync() }
    }
}
