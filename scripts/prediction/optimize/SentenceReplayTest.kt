package se.haya.skk.dictionary

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
