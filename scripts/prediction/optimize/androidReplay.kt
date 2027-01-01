package se.haya.skk.dictionary

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import java.util.Properties
import org.junit.Test
import org.junit.runner.RunWith
import se.haya.skk.core.ScreenPredictionRanker

@RunWith(AndroidJUnit4::class)
class AndroidSentenceReplayTest {
    @Test fun replay() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        val model = checkNotNull(arguments.getString("model"))
        val scenario = checkNotNull(arguments.getString("scenario"))
        val context = instrumentation.targetContext
        val assets = instrumentation.context.assets
        val work = File(context.cacheDir, "prediction-optimize").apply { mkdirs() }
        fun asset(name: String): File = work.resolve(name).also { target ->
            assets.open("prediction-optimize/$name").use { input ->
                target.outputStream().use { input.copyTo(it) }
            }
        }
        val input = asset("input.tsv")
        val official = asset("SKK-JISYO.L")
        val personal = asset("personal.skk")
        val hash = MessageDigest.getInstance("SHA-256").digest(official.readBytes()).joinToString("") {
            "%02x".format(it)
        }
        require(hash == "d3ff9ed7f6b614cda8fff11faedb509fe8ce9892e8412eb04f1e0883743327ff") {
            "SKK-JISYO.L の SHA-256 が一致しません"
        }
        val settings = if (model == "C") null else asset("settings.properties").also { file ->
            val properties = Properties()
            file.reader(Charsets.UTF_8).use { properties.load(it) }
            if (arguments.getString("asset") == "true") {
                properties.setProperty("asset", asset("ranker.tsv.gz").canonicalPath)
                file.writer(Charsets.UTF_8).use { properties.store(it, null) }
            } else {
                require(properties.getProperty("asset") == null) {
                    "辞書資産を差し替える設定には --asset が必要です"
                }
            }
        }
        val ranker = ScreenPredictionRanker::class.java
        val load = ranker.methods.firstOrNull { it.name == "loadExperiment" && it.parameterCount == 1 }
        val layout = ranker.methods.firstOrNull { it.name == "setExperimentQwerty" && it.parameterCount == 1 }
        check(settings == null || load != null && layout != null) { "実験用の予測順位パッチが必要です" }
        load?.invoke(null, settings)
        val sentences = readReplaySentences(input)
        // Android の View と InputConnection をメインスレッドで作成します。
        var evaluated: Result<Unit>? = null
        instrumentation.runOnMainSync {
            evaluated = runCatching {
                SentenceReplay(context, official, personal).use { replay ->
                    replay.evaluate(sentences, model, scenario, work.resolve("results.tsv"),
                        work.resolve("results.trace.tsv")) { layout?.invoke(null, it) }
                }
            }
        }
        checkNotNull(evaluated).getOrThrow()
    }
}
