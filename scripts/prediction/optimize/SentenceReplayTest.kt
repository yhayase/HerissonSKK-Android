package se.haya.skk.dictionary

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import se.haya.skk.core.ScreenPredictionRanker

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SentenceReplayTest {
    @Test fun screenQwertyTerminalNUsesOnlyCharacterKeysInDirectInput() {
        val paths = QwertyPaths()
        assertTrue(paths.shortest("ん", conversion = false) in setOf("nn", "n'"))
        assertEquals("n", paths.shortest("ん", conversion = true))
    }

    @Test fun reportsActualUnitCostsAndDistinguishesPredictionFromConversion() {
        val directory = Files.createTempDirectory("prediction-units").toFile()
        try {
            val surfaces = "甲乙丙丁戊己庚辛".map { "仮候補$it" }
            val official = directory.resolve("official").apply {
                writeText(";; okuri-nasi entries.\nい /${surfaces.joinToString("/")}/\n", charset("EUC-JP"))
            }
            val personal = directory.resolve("personal").apply { writeText(";; okuri-nasi entries.\n") }
            val intents = listOf(ReplayIntent("シーズン", "しーずん")) +
                surfaces.map { ReplayIntent(it, "い") } + ReplayIntent("対象外", "-")
            val sentences = intents.mapIndexed { index, intent ->
                ReplaySentence(ReplayKey("tune", "web", "doc", index.toString()), listOf(intent))
            }
            val ranker = ScreenPredictionRanker::class.java
            ranker.methods.firstOrNull { it.name == "loadExperiment" && it.parameterCount == 1 }?.invoke(null, null)
            SentenceReplay(RuntimeEnvironment.getApplication(), official, personal).use { replay ->
                replay.evaluate(sentences, "C", "fresh", directory.resolve("results.tsv"), directory.resolve("trace.tsv"))
            }

            val lines = directory.resolve("results.units.tsv").readLines()
            assertEquals("model\tdomain\tdoc\tsentence\tlayout\tintent\tmanual\tactual\tpredicted", lines.first())
            val units = lines.drop(1).map { it.split('\t') }.groupBy { it[4] }
            val replayed = directory.resolve("results.tsv").readLines().drop(1).map { it.split('\t') }
                .associateBy { it.take(5) }
            assertEquals(setOf("ten", "qwerty"), units.keys)
            for (layout in units.values) {
                assertEquals((0..surfaces.size).map(Int::toString), layout.map { it[3] })
                val prediction = layout.first()
                assertEquals("1", prediction[8])
                assertTrue(prediction[7].toInt() < prediction[6].toInt())
                val conversions = layout.drop(1).filter { it[8] == "0" }
                assertTrue(conversions.isNotEmpty())
                assertTrue(conversions.all { it[6] == it[7] })
                for (unit in layout) {
                    val result = replayed.getValue(unit.take(5))
                    assertEquals("1", unit[5])
                    assertEquals("ok", result[7])
                    assertEquals(result[5].toInt(), unit[7].toInt())
                    assertEquals(result[6].toInt(), unit[6].toInt() - unit[7].toInt())
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun `長いひらがなの候補を選ぶと後続文節まで一度に確定する`() {
        val load = ScreenPredictionRanker::class.java.methods.firstOrNull {
            it.name == "loadExperiment" && it.parameterCount == 1
        }
        assumeTrue(load != null)
        val directory = Files.createTempDirectory("prediction-grouped").toFile()
        try {
            val parts = listOf("あ", "いう", "えお", "かき", "くけこ")
            val surface = parts.joinToString("")
            val asset = directory.resolve("asset.tsv.gz")
            GZIPOutputStream(asset.outputStream()).bufferedWriter().use { writer ->
                writer.write("screen-prediction\t1\nL\tあ\tあ\tchunk\t1\t0\n")
                writer.write("L\t$surface\t$surface\tchunk\t100\t100\n")
            }
            val settings = directory.resolve("settings.properties").apply { writeText("asset=${asset.name}\n") }
            val official = directory.resolve("official").apply {
                writeText(";; okuri-nasi entries.\nよ /世/\n", charset("EUC-JP"))
            }
            val personal = directory.resolve("personal").apply { writeText(";; okuri-nasi entries.\n") }
            val intents = parts.map { ReplayIntent(it, it) } + ReplayIntent("。", "。")
            val sentence = ReplaySentence(ReplayKey("tune", "web", "doc", "1"), intents)
            checkNotNull(load).invoke(null, settings)
            try {
                SentenceReplay(RuntimeEnvironment.getApplication(), official, personal).use { replay ->
                    replay.evaluate(listOf(sentence), "test", "fresh", directory.resolve("results.tsv"),
                        directory.resolve("trace.tsv"))
                }
            } finally {
                load.invoke(null, null)
            }

            val results = directory.resolve("results.tsv").readLines().drop(1).map { it.split('\t') }
            val units = directory.resolve("results.units.tsv").readLines().drop(1).map { it.split('\t') }
                .groupBy { it[4] }
            val traces = directory.resolve("trace.tsv").readLines().drop(1).map { it.split('\t') }
            assertEquals(setOf("ten", "qwerty"), units.keys)
            for (result in results) {
                val layout = units.getValue(result[4])
                assertEquals("ok", result[7])
                assertEquals((1..intents.size).map(Int::toString), layout.map { it[5] })
                assertEquals(parts.size, layout.count { it[8] == "1" })
                assertTrue(layout.first()[7].toInt() in 1..2)
                assertTrue(layout.drop(1).take(parts.size - 1).all { it[7] == "0" && it[8] == "1" })
                assertEquals(layout.last()[6], layout.last()[7])
                assertEquals(result[5].toInt(), layout.sumOf { it[7].toInt() })
                assertEquals(result[6].toInt(), layout.sumOf { it[6].toInt() - it[7].toInt() })
                val tap = traces.single { it[4] == result[4] && it[9].isNotEmpty() }
                assertEquals("1", tap[5])
                assertTrue(tap[8].split('|')[tap[9].toInt() - 1].startsWith("$surface:"))
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun replay() {
        val config = File(checkNotNull(System.getProperty("prediction.optimize.config"))).readLines()
        val (input, official, personal, output) = config.take(4).map(::File)
        val scenario = config[4]
        val serve = config[5] == "--serve"
        val fullDictionary = "d3ff9ed7f6b614cda8fff11faedb509fe8ce9892e8412eb04f1e0883743327ff"
        require(java.security.MessageDigest.getInstance("SHA-256").digest(official.readBytes()).joinToString("") {
            "%02x".format(it)
        } == fullDictionary) { "SKK-JISYO.L の SHA-256 が一致しません: $official" }
        val sentences = readReplaySentences(input)
        val ranker = ScreenPredictionRanker::class.java
        val load = ranker.methods.firstOrNull { it.name == "loadExperiment" && it.parameterCount == 1 }
        val layout = ranker.methods.firstOrNull { it.name == "setExperimentQwerty" && it.parameterCount == 1 }
        SentenceReplay(RuntimeEnvironment.getApplication(), official, personal).use { replay ->
            fun run(model: String, settings: File?, result: File) {
                check(settings == null || load != null) { "実験用の予測順位パッチが必要です" }
                load?.invoke(null, settings)
                replay.evaluate(sentences, model, scenario, result, File(result.parentFile, result.nameWithoutExtension + ".trace.tsv")) {
                    layout?.invoke(null, it)
                }
            }
            if (!serve) {
                run("C", null, output.resolve("results.tsv"))
                return
            }
            val requests = output.resolve("requests")
            requests.mkdirs()
            requests.resolve("ready").writeText("")
            while (!requests.resolve("stop").exists()) {
                val pending = requests.listFiles().orEmpty().filter { it.name.endsWith(".request.tsv") }
                    .sortedBy { it.name }
                if (pending.isEmpty()) {
                    Thread.sleep(100)
                    continue
                }
                for (request in pending) {
                    val model = request.name.removeSuffix(".request.tsv")
                    val response = requests.resolve("$model.done.tsv")
                    if (response.exists()) continue
                    val status = try {
                        val fields = request.readText().trimEnd('\n', '\r').split('\t')
                        require(fields.size == 2) { "実験要求の形式が不正です" }
                        run(model, fields[0].takeIf(String::isNotEmpty)?.let(::File), File(fields[1]))
                        "OK"
                    } catch (error: Exception) {
                        error.printStackTrace()
                        val message = (error.cause ?: error).toString().replace(Regex("[\\t\\r\\n]"), " ")
                        "ERROR\t$message"
                    }
                    val temp = requests.resolve("$model.done.tmp")
                    temp.writeText(status + "\n")
                    Files.move(temp.toPath(), response.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    request.delete()
                }
            }
        }
    }
}
