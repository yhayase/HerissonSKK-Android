package se.haya.skk

import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.widget.TextView
import android.widget.Button
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.haya.skk.core.TouchCandidatePageMeasurement

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class CandidateStatusViewTest {
    @Test fun `通常表示は書記素境界で制限し巨大な一文字をレイアウトしない`() {
        val family = "👩‍💻"
        val source = family.repeat(120) + "末尾"
        val preview = CandidateTextBounds.preview(source)
        assertTrue(preview.truncated)
        assertEquals(family.repeat(CandidateTextBounds.NORMAL_CLUSTERS), preview.text)
        assertValidUtf16(preview.text)

        val giant = "a" + "\u0301".repeat(CandidateTextBounds.NORMAL_SCAN_UTF16 * 2)
        val giantPreview = CandidateTextBounds.preview(giant)
        assertTrue(giantPreview.truncated)
        assertEquals(CandidateTextBounds.LONG_GRAPHEME_PLACEHOLDER, giantPreview.text)
        assertTrue(giantPreview.text.length < 64)

        val oneMiB = "候".repeat(1_048_576)
        val oneMiBPreview = CandidateTextBounds.preview(oneMiB)
        assertEquals(CandidateTextBounds.NORMAL_CLUSTERS, oneMiBPreview.text.length)
        assertTrue(oneMiBPreview.truncated)
        assertTrue(CandidateTextBounds.page(oneMiB, 0).text.length <=
            CandidateTextBounds.DETAIL_SCAN_UTF16)

        // Unicode 15.1 で追加された ZWJ 列も、端末 OS の Unicode 版に依存せず一文字として扱います。
        val headShakingHorizontally = "🙂‍↔️"
        val recent = CandidateTextBounds.preview(headShakingHorizontally.repeat(120))
        assertEquals(headShakingHorizontally.repeat(CandidateTextBounds.NORMAL_CLUSTERS), recent.text)
    }

    @Test fun `全文ページは通常書記素を保ち巨大書記素だけ明示してコードポイント境界で分割する`() {
        val ordinary = ("候補👩‍💻注釈e\u0301").repeat(900)
        val ordinaryPages = pages(ordinary)
        assertEquals(ordinary, ordinaryPages.joinToString("") { it.text })
        assertTrue(ordinaryPages.none { it.splitLongGrapheme })
        ordinaryPages.forEach { assertValidUtf16(it.text) }

        val giant = "x" + "\u0301".repeat(CandidateTextBounds.DETAIL_SCAN_UTF16 * 2) + "終"
        val giantPages = pages(giant)
        assertEquals(giant, giantPages.joinToString("") { it.text })
        assertTrue(giantPages.any { it.splitLongGrapheme })
        giantPages.forEach { assertValidUtf16(it.text) }
    }

    @Test fun `カーソル直前の巨大書記素は全文を通常表示へ展開しない`() {
        val giant = "a" + "\u0301".repeat(65_535)
        val preview = CandidateTextBounds.previewBeforeCursor(giant, giant.length, 48)
        assertEquals(CandidateTextBounds.LONG_GRAPHEME_PLACEHOLDER, preview.text)
        assertTrue(preview.truncated)

        val ordinary = "先頭" + "👩🏽‍💻".repeat(70)
        val tail = CandidateTextBounds.previewBeforeCursor(ordinary, ordinary.length, 48)
        assertEquals("👩🏽‍💻".repeat(48), tail.text)
        assertTrue(tail.truncated)
    }

    @Test fun `候補変更で全文を閉じ未修飾左右だけがページ操作になる`() {
        val context = RuntimeEnvironment.getApplication()
        val view = CandidateStatusView(context).apply { physicalPresentation = true }
        val first = "候補".repeat(3000)
        val identity = CandidateDetailIdentity(0, first, null)
        view.show(detailPresentation("状態", identity,
            listOf(CandidateDetailSection("候補本文", first))))
        candidateTile(view).performLongClick()
        assertTrue(view.isDetailOpen)
        val initial = view.findViewById<TextView>(R.id.candidate_detail_text).text.toString()

        assertTrue(view.handleDetailPaging(key(KeyEvent.KEYCODE_DPAD_RIGHT)))
        val advanced = view.findViewById<TextView>(R.id.candidate_detail_text).text.toString()
        assertTrue(initial != advanced)
        assertFalse(view.handleDetailPaging(key(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.META_CTRL_ON)))
        assertEquals(advanced, view.findViewById<TextView>(R.id.candidate_detail_text).text.toString())

        view.show(detailPresentation("次", CandidateDetailIdentity(1, "別候補", null),
            listOf(CandidateDetailSection("候補本文", "別候補"))))
        assertFalse(view.isDetailOpen)
    }

    @Test fun `同じ候補識別子でも全文参照が変われば古いページ位置を破棄する`() {
        val view = CandidateStatusView(RuntimeEnvironment.getApplication()).apply { physicalPresentation = true }
        val selected = "候補"
        val identity = CandidateDetailIdentity(0, selected, null)
        val long = "本文".repeat(4000)
        view.show(detailPresentation("状態", identity,
            listOf(CandidateDetailSection("候補本文", long))))
        candidateTile(view).performLongClick()
        repeat(3) { assertTrue(view.handleDetailPaging(key(KeyEvent.KEYCODE_DPAD_RIGHT))) }
        assertTrue(view.isDetailOpen)

        val short = "短い"
        view.show(detailPresentation("状態", identity,
            listOf(CandidateDetailSection("候補本文", short))))
        assertFalse(view.isDetailOpen)
        candidateTile(view).performLongClick()
        assertTrue(view.findViewById<TextView>(R.id.candidate_detail_text).text.toString().contains(short))
        assertTrue(view.handleDetailPaging(key(KeyEvent.KEYCODE_DPAD_RIGHT)))
    }

    @Test fun `候補本文が長くても一覧展開ボタンを出さない`() {
        val view = CandidateStatusView(RuntimeEnvironment.getApplication()).apply { physicalPresentation = true }
        view.show(detailPresentation("", CandidateDetailIdentity(0, "長い本文", null),
            listOf(CandidateDetailSection("注釈", "長い注釈".repeat(100)))))
        layout(view, 480)
        assertEquals(View.GONE, view.findViewById<View>(R.id.candidate_full_detail).visibility)
        assertFalse(view.isDetailOpen)
        candidateTile(view).performLongClick()
        assertTrue(view.isDetailOpen)
    }

    @Test fun `インライン候補では全文ボタンを表示しない`() {
        val view = CandidateStatusView(RuntimeEnvironment.getApplication())
        val candidate = "実測幅で省略される候補本文".repeat(40)
        view.show(CandidateStatusPresentation(
            text = "状態",
            detailIdentity = CandidateDetailIdentity(0, candidate, null),
            detailSections = listOf(CandidateDetailSection("候補本文", candidate)),
            selectedPreviewTruncated = true,
        ))
        assertEquals(View.GONE, view.findViewById<View>(R.id.candidate_full_detail).visibility)
    }

    @Test fun `狭い実測幅と大きい文字でも候補領域全体を画面高の四割以内にする`() {
        val context = RuntimeEnvironment.getApplication()
        val previousFontScale = context.resources.configuration.fontScale
        context.resources.configuration.fontScale = 2f
        val view = CandidateStatusView(context).apply { physicalPresentation = true }
        view.show(detailPresentation("長い状態\n".repeat(200),
            CandidateDetailIdentity(0, "候補".repeat(2000), "注釈"), listOf(
                CandidateDetailSection("候補本文", "候補".repeat(2000)),
                CandidateDetailSection("注釈", "注釈"),
            )))
        candidateTile(view).performLongClick()
        val density = context.resources.displayMetrics.density
        val width = (240 * density).toInt()
        val height = (640 * density).toInt()
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST),
        )
        assertTrue(view.availableContentWidthDp() in 1f..208f)
        assertTrue(view.measuredHeight <= (context.resources.configuration.screenHeightDp * density * .4f).toInt())
        val innerWidth = width - (32 * density).toInt()
        for (id in listOf(R.id.candidate_detail_previous, R.id.candidate_detail_next,
            R.id.candidate_detail_close)) {
            val button = view.findViewById<Button>(id)
            assertTrue("操作ボタンが狭幅の内側を超えています: ${button.measuredWidth} > $innerWidth",
                button.measuredWidth <= innerWidth)
        }
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        view.scrollTo(0, 100)
        view.show(detailPresentation("次の候補", CandidateDetailIdentity(1, "別", null),
            listOf(CandidateDetailSection("候補本文", "別"))))
        assertEquals(0, view.scrollY)
        context.resources.configuration.fontScale = previousFontScale
    }

    @Test fun `全文表示は通常表示より拡張しても画面高の四割以内に収まる`() {
        val context = RuntimeEnvironment.getApplication()
        val view = CandidateStatusView(context).apply { physicalPresentation = true }
        val width = View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY)
        val height = View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.AT_MOST)
        view.show(CandidateStatusPresentation("ひらがな",
            menuItems = listOf(CandidateMenuItem('a', "候補"))))
        view.measure(width, height)
        val normalHeight = view.measuredHeight

        view.show(detailPresentation("候補\n".repeat(100),
            CandidateDetailIdentity(0, "候補", null),
            listOf(CandidateDetailSection("候補本文", "本文".repeat(1000)))))
        view.measure(width, height)
        assertTrue(view.measuredHeight >= normalHeight)
        assertEquals(View.GONE, view.findViewById<View>(R.id.candidate_full_detail).visibility)

        candidateTile(view).performLongClick()
        view.measure(width, height)
        assertTrue(view.measuredHeight > normalHeight)
        assertTrue(view.measuredHeight <= (context.resources.configuration.screenHeightDp *
            context.resources.displayMetrics.density * .4f).toInt())
    }

    @Test @Config(qualifiers = "w640dp-h800dp")
    fun `画面候補は上下二段で物理候補は縦に並ぶ`() {
        val view = CandidateStatusView(RuntimeEnvironment.getApplication())
        val items = "asdf".mapIndexed { index, label -> CandidateMenuItem(label, "候補$index") }
        view.show(CandidateStatusPresentation("", menuItems = items))
        layout(view, 640)
        fun tiles() = descendants(view).filter { it.contentDescription?.toString()?.contains("候補") == true && it !is Button }
        fun rowLocations() = tiles().map { tile -> android.graphics.Rect(0, 0, tile.width, tile.height).also {
            view.offsetDescendantRectToMyCoords(tile, it)
        }.top }
        assertEquals(2, rowLocations().distinct().size)
        view.physicalPresentation = true
        view.show(CandidateStatusPresentation("", menuItems = items))
        layout(view, 640)
        val locations = tiles().map { tile -> android.graphics.Rect(0, 0, tile.width, tile.height).also {
            view.offsetDescendantRectToMyCoords(tile, it)
        }.top }
        assertEquals(4, locations.distinct().size)
    }

    @Test @Config(qualifiers = "w640dp-h320dp")
    fun `ページ件数は実際の候補幅から計算する`() {
        val view = CandidateStatusView(RuntimeEnvironment.getApplication())
        layout(view, 640)
        val short = view.measureTouchPage(List(7) { "候補" }, 0).count
        val long = view.measureTouchPage(List(7) { "非常に長い候補".repeat(400) }, 0).count
        assertTrue(short > long)
        assertEquals(2, long)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(sdk = [35], qualifiers = "w760dp-h800dp")
    fun `短い画面候補は一段に7件を超えて並び8件目もタップできる`() {
        val view = CandidateStatusView(RuntimeEnvironment.getApplication()).apply { reserveTouchViewport = true }
        val items = ('A'..'L').mapIndexed { index, letter ->
            CandidateMenuItem(' ', letter.toString(), target = CandidateTapTarget(1, 1, index, Any(), 0))
        }
        layout(view, 760)
        assertEquals(items.size, view.measureTouchPage(items.map { it.text }, 0).count)

        view.show(CandidateStatusPresentation("", menuItems = items, showPageControls = true))
        layout(view, 760)
        val tiles = descendants(view).filter { tile -> items.any { it.text == tile.contentDescription } }
        assertEquals(items.map { it.text }, tiles.map { it.contentDescription })
        assertEquals(1, tiles.map { it.parent }.distinct().size)
        var tapped: CandidateTapTarget? = null
        view.setOnCandidateTapListener { tapped = it }
        assertTrue(tiles[7].performClick())
        assertSame(items[7].target, tapped)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(sdk = [35], qualifiers = "w320dp-h800dp")
    fun `長い下段が収まらない列でも上段の候補を順位順に表示する`() {
        val view = CandidateStatusView(RuntimeEnvironment.getApplication()).apply { reserveTouchViewport = true }
        val long = "長".repeat(LongCandidateBodyView.CHUNK_SIZE + 1)
        val texts = listOf("A", "B", "C", long)
        val items = texts.map { CandidateMenuItem(' ', it) }
        layout(view, 320)
        assertEquals(TouchCandidatePageMeasurement(3, false), view.measureTouchPage(texts, 0))
        assertEquals(TouchCandidatePageMeasurement(1, true), view.measureTouchPage(texts, 3))
        assertEquals(TouchCandidatePageMeasurement(2, false), view.measureTouchPage(listOf(long, "A"), 0))

        view.show(CandidateStatusPresentation("", menuItems = items, showPageControls = true))
        layout(view, 320)
        val tileA = descendants(view).single { it.contentDescription == "A" }
        val tileB = descendants(view).single { it.contentDescription == "B" }
        val tileC = descendants(view).single { it.contentDescription == "C" }
        assertSame(tileA.parent, tileC.parent)
        assertEquals(tileA.left, tileB.left)
        val blank = (tileB.parent as android.view.ViewGroup).getChildAt(1)
        assertEquals(tileC.left, blank.left)
        assertEquals(tileC.width, blank.width)
        assertTrue(descendants(view).none { it is LongCandidateBodyView })
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(sdk = [35], qualifiers = "w320dp-h800dp")
    fun `ページ操作を表示しないときはその分の幅を候補に使える`() {
        val view = CandidateStatusView(RuntimeEnvironment.getApplication()).apply { reserveTouchViewport = true }
        val texts = listOf("AAAAAAAAAA", "BBBBBBBBBB", "CCCCCCCCCC")
        layout(view, 320)
        assertEquals(2, view.measureTouchPage(texts, 0, pageControls = true).count)
        assertEquals(3, view.measureTouchPage(texts, 0, pageControls = false).count)
    }

    @Test
    @Config(qualifiers = "w640dp-h320dp")
    fun `注釈は候補より小さく淡く表示しラベルとともに読み上げる`() {
        val view = CandidateStatusView(RuntimeEnvironment.getApplication()).apply {
            physicalPresentation = true
        }
        view.show(CandidateStatusPresentation("状態", menuItems = listOf(
            CandidateMenuItem('a', "候補", "説明"))))
        view.measure(View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.AT_MOST))
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        val tile = descendants(view).first { it.contentDescription?.toString() == "a: 候補、注釈: 説明" } as android.view.ViewGroup
        val candidate = tile.getChildAt(1) as TextView
        val annotation = tile.getChildAt(2) as TextView
        assertEquals("候補", candidate.text.toString())
        assertEquals("説明", annotation.text.toString())
        assertTrue(annotation.textSize < candidate.textSize)
        assertTrue(annotation.currentTextColor != candidate.currentTextColor)
        assertTrue(tile.contentDescription.contains("a: 候補、注釈: 説明"))
        assertTrue(tile.right <= view.width)
    }

    @Test
    fun `タッチ候補の注釈は行に出さず長押し詳細に残し物理表示では表示する`() {
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val view = CandidateStatusView(activity)
        activity.setContentView(view)
        listOf(CandidateTargetKind.PREDICTION, CandidateTargetKind.CONVERSION).forEachIndexed { index, kind ->
            val target = CandidateTapTarget(1, 1, index, Any(), 0, kind)
            val candidate = "候補$index"
            val annotation = "注釈$index"
            val item = CandidateMenuItem(('a'.code + index).toChar(), candidate, annotation, target)
            view.show(CandidateStatusPresentation("", menuItems = listOf(item)))
            val tile = descendants(view).first { it.contentDescription == candidate } as android.view.ViewGroup
            assertEquals(1, tile.childCount)
            layout(view, 480)
            assertTrue(tile.performLongClick())
            val popup = requireNotNull(view.annotationPopup)
            assertTrue(popup.isShowing)
            assertEquals(annotation, popup.body.adapter.getItem(0))
            assertEquals(View.GONE, (view.findViewById<View>(R.id.candidate_detail_text).parent as View).visibility)
        }

        val physicalItem = CandidateMenuItem('a', "物理候補", "物理注釈",
            CandidateTapTarget(1, 1, 0, Any(), 0, CandidateTargetKind.CONVERSION))
        view.physicalPresentation = true
        view.show(CandidateStatusPresentation("", menuItems = listOf(physicalItem)))
        val physicalTile = descendants(view).first { it.contentDescription?.toString()?.contains("物理注釈") == true }
            as android.view.ViewGroup
        assertEquals("物理注釈", (physicalTile.getChildAt(2) as TextView).text.toString())
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun `物理候補は本文位置を揃え注釈を右側一行に置き行を区切る`() {
        val view = CandidateStatusView(RuntimeEnvironment.getApplication()).apply {
            physicalPresentation = true
        }
        view.show(CandidateStatusPresentation("", menuItems = listOf(
            CandidateMenuItem('a', "注釈なしの候補本文"),
            CandidateMenuItem('s', "折り返しても省略しない長い候補本文".repeat(4), "非常に長い注釈".repeat(20)),
        )))
        layout(view, 360)
        val tiles = descendants(view).filterIsInstance<android.view.ViewGroup>()
            .filter { it.contentDescription?.toString()?.contains("候補本文") == true }
        assertEquals(2, tiles.size)
        val firstBody = tiles[0].getChildAt(1) as TextView
        val secondBody = tiles[1].getChildAt(1) as TextView
        val annotation = tiles[1].getChildAt(2) as TextView
        assertEquals(firstBody.left, secondBody.left)
        assertTrue(annotation.left >= secondBody.right)
        assertEquals(1, annotation.maxLines)
        assertEquals(android.text.TextUtils.TruncateAt.END, annotation.ellipsize)
        assertEquals(Int.MAX_VALUE, secondBody.maxLines)
        assertEquals(null, secondBody.ellipsize)
        val menu = tiles.first().parent.parent as android.widget.LinearLayout
        assertTrue(menu.dividerDrawable != null)
        assertEquals(android.widget.LinearLayout.SHOW_DIVIDER_MIDDLE, menu.showDividers)
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun `物理ページ件数はラベル上限と折り返し後の実高さから決める`() {
        val view = CandidateStatusView(RuntimeEnvironment.getApplication())
        val short = List(9) { "候補$it" to null }
        val long = List(9) { "長い候補本文".repeat(400) to "注釈" }
        val shortCapacity = view.physicalPageCapacity(short, 0, labelLimit = 7)
        assertTrue(shortCapacity in 3..7)
        assertTrue(view.physicalPageCapacity(long, 0, labelLimit = 7) in 1 until shortCapacity)
        assertEquals(2, view.physicalPageCapacity(short, 7, labelLimit = 7))
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun `物理ページは実際に収まる最大行まで使い登録見出し分を先に空ける`() {
        val context = RuntimeEnvironment.getApplication()
        val candidates = List(16) { "候補$it" to "注釈$it" }
        val probe = CandidateStatusView(context)
        val capacity = probe.physicalPageCapacity(candidates, 0, labelLimit = 16)
        fun laidOut(count: Int, presentation: CandidateStatusPresentation? = null): CandidateStatusView =
            CandidateStatusView(context).apply {
                physicalPresentation = true
                show(presentation ?: CandidateStatusPresentation("", menuItems = (0 until count).map {
                    CandidateMenuItem(('a'.code + it).toChar(), candidates[it].first, candidates[it].second)
                }))
                measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.AT_MOST))
                layout(0, 0, measuredWidth, measuredHeight)
            }
        assertFalse("算出した物理ページが表示高を超えています", laidOut(capacity).canScrollVertically(1))
        assertTrue("表示高に収まらない次の行までページへ含めています",
            laidOut(capacity + 1).canScrollVertically(1))

        val registration = CandidateStatusPresentation(
            "",
            expandedStatus = true,
            registration = RegistrationPresentation(
                titleReading = "てすと",
                parentReading = null,
                text = "本文",
                cursor = 2,
                composingStart = null,
                composingEnd = null,
                completionStart = null,
                completionEnd = null,
                canEdit = true,
                canRegister = true,
                saving = false,
            ),
        )
        val header = probe.physicalHeaderHeight(registration, 360)
        val registrationCapacity = probe.physicalPageCapacity(candidates, 0, 16,
            reservedHeaderHeightPx = header)
        val withRows = registration.copy(menuItems = (0 until registrationCapacity).map {
            CandidateMenuItem(('a'.code + it).toChar(), candidates[it].first, candidates[it].second)
        })
        assertFalse("登録見出しを含む物理ページが表示高を超えています",
            laidOut(registrationCapacity, withRows).canScrollVertically(1))
    }

    @Test @Config(sdk = [26, 30, 35], qualifiers = "night")
    fun `夜間の長文候補は新規行と再利用行の両方で文字色を保つ`() {
        val context = RuntimeEnvironment.getApplication()
        val view = CandidateStatusView(context)
        view.show(CandidateStatusPresentation(""))
        val longText = "長".repeat(LongCandidateBodyView.CHUNK_SIZE + 1)
        val presentation = CandidateStatusPresentation("", menuItems = listOf(CandidateMenuItem(' ', longText)))
        view.show(presentation)
        val body = descendants(view).filterIsInstance<LongCandidateBodyView>().single()
        val color = se.haya.skk.input.KeyboardColors.resolve(context).text
        assertEquals(0xffeeeeee.toInt(), color)
        val row = body.adapter.getView(0, null, body) as TextView
        assertEquals(color, row.currentTextColor)
        row.setTextColor(android.graphics.Color.BLACK)
        val recycled = body.adapter.getView(1, row, body) as TextView
        assertSame(row, recycled)
        assertEquals(color, recycled.currentTextColor)
        assertEquals("長", recycled.text.toString())
    }

    @Test @Config(sdk = [26, 30, 35], qualifiers = "notnight")
    fun `同じ表示では色や候補を再設定せず色の設定変更と新しい候補を反映する`() {
        val context = RuntimeEnvironment.getApplication()
        val view = CandidateStatusView(context)
        val presentation = CandidateStatusPresentation("", menuItems = listOf(CandidateMenuItem(' ', "候補")),
            showPageControls = true, canPreviousPage = true)
        fun tile(label: String) = descendants(view).single { it.contentDescription == label }
        view.show(presentation)
        val previous = descendants(view).filterIsInstance<Button>()
            .single { it.contentDescription == "前の候補ページ" }
        val background = previous.background
        val candidate = tile("候補")
        view.show(presentation)
        assertSame(background, previous.background)
        assertSame(candidate, tile("候補"))

        val changed = presentation.copy(menuItems = listOf(CandidateMenuItem(' ', "新候補")))
        view.show(changed)
        val newCandidate = tile("新候補") as android.view.ViewGroup
        assertTrue(candidate !== newCandidate)
        assertEquals(android.graphics.Color.BLACK, (newCandidate.getChildAt(0) as TextView).currentTextColor)
        assertSame(background, previous.background)

        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        try {
            RuntimeEnvironment.setQualifiers("+night")
            view.show(changed)
            assertTrue(background !== previous.background)
            assertEquals(0xffeeeeee.toInt(), previous.currentTextColor)
            assertEquals(0xffeeeeee.toInt(), (tile("新候補") as android.view.ViewGroup)
                .let { (it.getChildAt(0) as TextView).currentTextColor })
            val nightBackground = previous.background
            view.show(changed.copy(menuItems = listOf(CandidateMenuItem(' ', "夜間候補"))))
            assertEquals(0xffeeeeee.toInt(), ((tile("夜間候補") as android.view.ViewGroup)
                .getChildAt(0) as TextView).currentTextColor)
            assertSame(nightBackground, previous.background)
        } finally {
            RuntimeEnvironment.setQualifiers(originalQualifiers)
        }
    }

    @Test fun `無効なページ三角は文字自体をグレー表示する`() {
        val view = CandidateStatusView(RuntimeEnvironment.getApplication())
        val disabled = CandidateStatusPresentation("", menuItems = listOf(CandidateMenuItem('a', "候補")),
            showPageControls = true, canPreviousPage = false, canNextPage = false)
        view.show(disabled)
        val previous = descendants(view).filterIsInstance<Button>()
            .single { it.contentDescription == "前の候補ページ" }
        previous.refreshDrawableState()
        val disabledColor = previous.currentTextColor
        view.show(disabled.copy(canPreviousPage = true))
        previous.refreshDrawableState()
        assertTrue(disabledColor != previous.currentTextColor)
        assertEquals(0xff9aa0a6.toInt(), disabledColor)
    }

    @Test fun `候補ページ更新は一覧全体の読み上げキャッシュを更新する`() {
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        shadowOf(activity.getSystemService(AccessibilityManager::class.java)).setEnabled(true)
        val view = CandidateStatusView(activity)
        activity.setContentView(view)
        val first = listOf(CandidateMenuItem('a', "候補3", "注釈3"))
        view.show(CandidateStatusPresentation("状態", menuItems = first))
        shadowOf(Looper.getMainLooper()).idle()
        val changes = mutableListOf<Int>()
        view.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun sendAccessibilityEventUnchecked(host: View, event: AccessibilityEvent) {
                if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
                    changes += event.contentChangeTypes
                }
                super.sendAccessibilityEventUnchecked(host, event)
            }
        }
        view.show(CandidateStatusPresentation("次", menuItems = first))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("候補が同じなのに一覧を再通知しました", changes.isEmpty())
        view.show(CandidateStatusPresentation("次", menuItems = listOf(
            CandidateMenuItem('a', "候補5", "注釈5"))))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("変更した候補の読み上げキャッシュが更新されません",
            changes.any { it and AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE != 0 })
        assertTrue(descendants(view).any { it.contentDescription?.toString() == "候補5" })
    }

    @Test
    @Config(qualifiers = "w480dp-h800dp")
    fun `登録状態は通常帯より広げて本文と操作案内を表示する`() {
        val view = CandidateStatusView(RuntimeEnvironment.getApplication())
        val width = View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY)
        val height = View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.AT_MOST)
        view.show(CandidateStatusPresentation("状態"))
        view.measure(width, height)
        val ordinary = view.measuredHeight
        view.show(CandidateStatusPresentation("", expandedStatus = true,
            registration = RegistrationPresentation("よみ", null, "本文▽変換中", 6,
                2, 6, null, null, canEdit = false, canRegister = false, saving = false)))
        view.measure(width, height)
        assertTrue(view.measuredHeight > ordinary)
        assertTrue(view.measuredHeight <= 320)
    }

    @Test fun `タッチ注釈窓は候補帯を広げず巨大本文を有界の行としてスクロールする`() {
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val view = CandidateStatusView(activity)
        activity.setContentView(view)
        val annotation = "注釈👩‍💻".repeat(20_000)
        val target = CandidateTapTarget(1, 1, 0, Any(), 0)
        val item = CandidateMenuItem('a', "候補", annotation, target)
        val presentation = CandidateStatusPresentation("", menuItems = listOf(item))
        view.show(presentation)
        layout(view, 480)
        val initialHeight = view.measuredHeight
        val initialContentHeight = (view.getChildAt(0)).measuredHeight
        var commits = 0
        var sizeChanges = 0
        view.setOnCandidateTapListener { commits++ }
        view.onContentSizeChanged = { sizeChanges++ }
        assertTrue(candidateTile(view).performLongClick())
        val popup = requireNotNull(view.annotationPopup)
        assertTrue(popup.isShowing)
        assertEquals(android.widget.PopupWindow.INPUT_METHOD_NOT_NEEDED, popup.window.inputMethodMode)
        assertEquals(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING,
            popup.window.softInputMode)
        assertFalse(popup.window.isFocusable)
        assertTrue(popup.window.isOutsideTouchable)
        layout(view, 480)
        assertEquals(initialHeight, view.measuredHeight)
        assertEquals(initialContentHeight, view.getChildAt(0).measuredHeight)
        assertEquals(0, commits)
        assertEquals(0, sizeChanges)
        assertFalse(descendants(popup.content).filterIsInstance<TextView>()
            .any { it.text == "前へ" || it.text == "次へ" || it.text == "閉じる" })
        val adapter = popup.body.adapter
        assertTrue(adapter.count > 1)
        val chunks = (0 until adapter.count).map { adapter.getItem(it) as String }
        assertEquals(annotation, chunks.joinToString(""))
        chunks.forEach { assertTrue(it.length <= LongCandidateBodyView.CHUNK_SIZE + 1); assertValidUtf16(it) }
        // 確定操作用の描画世代更新だけでは、同じ注釈のスクロール位置を失いません。
        view.show(presentation.copy(menuItems = listOf(item.copy(
            target = CandidateTapTarget(1, 2, 0, target.candidate, 0)))))
        assertTrue(popup.isShowing)
        view.show(presentation.copy(menuItems = listOf(item.copy(annotation = "別注釈"))))
        assertFalse(popup.isShowing)
        assertFalse(view.isDetailOpen)
    }

    @Test fun `注釈窓は構成変更と切離しで閉じる`() {
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val view = CandidateStatusView(activity)
        activity.setContentView(view)
        view.show(CandidateStatusPresentation("", menuItems = listOf(CandidateMenuItem(
            'a', "候補", "注釈", CandidateTapTarget(1, 1, 0, Any(), 0)))))
        layout(view, 480)
        candidateTile(view).performLongClick()
        val first = requireNotNull(view.annotationPopup)
        view.dispatchConfigurationChanged(android.content.res.Configuration(view.resources.configuration))
        assertFalse(first.isShowing)
        candidateTile(view).performLongClick()
        val second = requireNotNull(view.annotationPopup)
        activity.setContentView(View(activity))
        assertFalse(second.isShowing)
        assertFalse(view.isDetailOpen)
    }

    @Test fun `タッチ候補は外枠を持たず隣同士の縦線だけで区切る`() {
        val view = CandidateStatusView(RuntimeEnvironment.getApplication())
        view.show(CandidateStatusPresentation("", menuItems = listOf(
            CandidateMenuItem('a', "候補", "注釈"), CandidateMenuItem('s', "下候補"),
            CandidateMenuItem('d', "次候補"), CandidateMenuItem('f', "次の下候補"))))
        layout(view, 480)
        val tiles = descendants(view).filter { it.contentDescription == "候補" || it.contentDescription == "次候補" }
        val row = tiles.first().parent as android.widget.LinearLayout
        assertEquals(android.widget.LinearLayout.HORIZONTAL, row.orientation)
        assertEquals(android.widget.LinearLayout.SHOW_DIVIDER_MIDDLE, row.showDividers)
        assertTrue(row.dividerDrawable.intrinsicWidth > 0)
        assertEquals(2, row.childCount)
        val menu = row.parent as android.widget.LinearLayout
        assertEquals(android.widget.LinearLayout.SHOW_DIVIDER_NONE, menu.showDividers)
        assertEquals(null, menu.dividerDrawable)
        val body = (tiles.first() as android.view.ViewGroup).getChildAt(0) as TextView
        assertTrue(body.paintFlags and android.graphics.Paint.UNDERLINE_TEXT_FLAG != 0)
        // 枠のない通常背景は透明で、上下・外側の境界線を描画しません。
        val background = tiles.first().background as android.graphics.drawable.StateListDrawable
        assertTrue(background.current is android.graphics.drawable.GradientDrawable)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(sdk = [35], qualifiers = "w480dp-h800dp")
    fun `候補は17spと全角四分の一余白で左揃えにし上下の列幅を揃える`() {
        val view = CandidateStatusView(RuntimeEnvironment.getApplication())
        view.show(CandidateStatusPresentation("", menuItems = listOf(
            CandidateMenuItem('a', "短"), CandidateMenuItem('s', "長い下段"),
            CandidateMenuItem('d', "次の列"), CandidateMenuItem('f', "下"))))
        layout(view, 480)
        val tiles = listOf("短", "長い下段", "次の列", "下").map { text ->
            descendants(view).single { it.contentDescription == text } as android.view.ViewGroup
        }
        assertEquals(tiles[0].width, tiles[1].width)
        assertEquals(tiles[2].left, tiles[3].left)
        val body = tiles[0].getChildAt(0) as TextView
        assertEquals(17f * view.resources.displayMetrics.scaledDensity, body.textSize, .01f)
        val expectedPadding = kotlin.math.ceil(body.paint.measureText("あ") / 4f).toInt()
        assertEquals(expectedPadding, tiles[0].paddingLeft)
        assertEquals(expectedPadding, tiles[0].paddingRight)
        assertEquals(android.view.Gravity.START, body.gravity and android.view.Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(sdk = [35], qualifiers = "w480dp-h800dp")
    fun `予約候補領域は空欄と候補更新と長い状態表示で同じ高さを保つ`() {
        val view = CandidateStatusView(RuntimeEnvironment.getApplication()).apply { reserveTouchViewport = true }
        view.show(CandidateStatusPresentation(""))
        layout(view, 480)
        val height = view.measuredHeight
        assertEquals((72 * view.resources.displayMetrics.density).toInt(), height)
        view.show(CandidateStatusPresentation("状態\n".repeat(100), menuItems = listOf(CandidateMenuItem('a', "候補"))))
        layout(view, 480)
        assertEquals(height, view.measuredHeight)
        view.reserveTouchViewport = false
        layout(view, 480)
        assertTrue(view.measuredHeight > height)
    }

    @Test @Config(sdk = [35])
    fun `候補の実測幅で予約高と段数とページ件数を揃える`() {
        val view = CandidateStatusView(RuntimeEnvironment.getApplication()).apply { reserveTouchViewport = true }
        val items = List(4) { index ->
            CandidateMenuItem(' ', "短い候補$index", target = CandidateTapTarget(1, 1, index, Any(), 0))
        }
        val presentation = CandidateStatusPresentation("", menuItems = items, showPageControls = true)
        val selected = mutableListOf<Int>()
        view.setOnCandidateTapListener { selected += it.index }
        val long = listOf("候".repeat(LongCandidateBodyView.CHUNK_SIZE + 1), "次の候補", "次の列")
        fun tiles() = items.map { item -> descendants(view).single { it.contentDescription == item.text } }

        layout(view, 760)
        val wideHeight = view.measuredHeight
        view.show(presentation)
        layout(view, 760)
        assertEquals(wideHeight, view.measuredHeight)
        assertEquals(1, tiles().map { it.parent }.distinct().size)
        assertEquals(1, view.measureTouchPage(long, 0).count)
        tiles().forEach { it.performClick() }
        assertEquals(listOf(0, 1, 2, 3), selected)
        val pageButtons = descendants(view).filterIsInstance<Button>().filter { it.text in listOf("◀", "▶") }
        assertEquals(listOf(wideHeight, wideHeight), pageButtons.map { it.height })

        layout(view, 390)
        assertTrue(view.measuredHeight > wideHeight)
        assertEquals(2, view.measureTouchPage(long, 0).count)
        assertSame(tiles()[0].parent, tiles()[2].parent)
        assertSame(tiles()[1].parent, tiles()[3].parent)
        assertEquals(tiles()[0].left, tiles()[1].left)
        assertEquals(tiles()[2].left, tiles()[3].left)
    }

    @Test
    fun `同じ候補本文と表示幅なら新しい確定対象でも列幅と文字計測を再利用する`() {
        val view = CandidateStatusView(RuntimeEnvironment.getApplication()).apply { reserveTouchViewport = true }
        val text = "候".repeat(LongCandidateBodyView.CHUNK_SIZE + 1)
        val firstTarget = CandidateTapTarget(1, 1, 0, text, 0, CandidateTargetKind.PREDICTION)
        val secondTarget = CandidateTapTarget(1, 2, 0, text, 0, CandidateTargetKind.PREDICTION)
        val first = CandidateStatusPresentation("", menuItems = listOf(
            CandidateMenuItem(' ', text, target = firstTarget)), showPageControls = true)
        val second = first.copy(menuItems = listOf(CandidateMenuItem(' ', text, target = secondTarget)),
            selectedMenuIndex = 0)
        // 計測結果の参照を調べ、同じ値の再計算でも検出します。
        fun packing() = CandidateStatusView::class.java.getDeclaredField("renderedMenuPacking")
            .apply { isAccessible = true }.get(view)
        fun metrics() = CandidateStatusView::class.java.getDeclaredField("touchMetrics")
            .apply { isAccessible = true }.get(view)
        layout(view, 390)
        view.show(first)
        val firstPacking = packing()
        val firstMetrics = metrics()
        view.requestLayout()
        layout(view, 390)
        view.show(second)
        assertSame(firstPacking, packing())
        assertSame(firstMetrics, metrics())
        assertTrue(candidateTile(view).isSelected)
        var tapped: CandidateTapTarget? = null
        view.setOnCandidateTapListener { tapped = it }
        candidateTile(view).performClick()
        assertSame(secondTarget, tapped)

        // ページ操作欄と表示幅が変われば長い候補の列幅も変わります。
        view.show(second.copy(showPageControls = false))
        val withoutControls = packing()
        assertNotSame(firstPacking, withoutControls)
        layout(view, 760)
        assertNotSame(withoutControls, packing())
        view.dispatchConfigurationChanged(android.content.res.Configuration(view.resources.configuration))
        view.show(second)
        assertNotSame(firstMetrics, metrics())
        view.show(CandidateStatusPresentation(""))
        assertTrue((packing() as List<*>).isEmpty())
    }

    @Test @Config(sdk = [35])
    fun `同じ横幅でも大きな文字では候補領域を二段にする`() {
        val normal = RuntimeEnvironment.getApplication()
        val large = normal.createConfigurationContext(android.content.res.Configuration(normal.resources.configuration)
            .apply { fontScale = 2f })
        val texts = listOf("候".repeat(LongCandidateBodyView.CHUNK_SIZE + 1), "短い候補")
        fun capacity(context: android.content.Context): Int {
            val view = CandidateStatusView(context).apply { reserveTouchViewport = true }
            layout(view, 760)
            return view.measureTouchPage(texts, 0).count
        }
        assertEquals(1, capacity(normal))
        assertEquals(2, capacity(large))
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(sdk = [35], qualifiers = "w240dp-h800dp")
    fun `百文字の候補本文は固定領域の中で全文を折り返しスクロールして確定できる`() {
        val view = CandidateStatusView(RuntimeEnvironment.getApplication()).apply { reserveTouchViewport = true }
        val text = "長い候補文".repeat(20)
        val target = CandidateTapTarget(1, 1, 0, text, 0)
        var committed: CandidateTapTarget? = null
        view.setOnCandidateTapListener { committed = it }
        view.show(CandidateStatusPresentation("", menuItems = listOf(CandidateMenuItem('a', text, target = target))))
        layout(view, 240)
        val tile = descendants(view).single { it.contentDescription == text } as android.view.ViewGroup
        val body = tile.getChildAt(0) as TextView
        assertEquals(text, body.text.toString())
        assertEquals(null, body.ellipsize)
        assertTrue(body.width > 0)
        assertTrue(body.width <= view.width - tile.paddingLeft - tile.paddingRight)
        assertTrue(body.paint.measureText(text) > body.width)
        assertTrue(body.layout.lineCount > 1)
        assertEquals(text.length, body.layout.getLineEnd(body.layout.lineCount - 1))
        assertTrue(tile.height > view.height)
        assertTrue(view.canScrollVertically(1))
        view.scrollTo(0, view.getChildAt(0).height)
        assertTrue(view.scrollY > 0)
        tile.performClick()
        assertTrue(committed === target)
        assertEquals(text, committed?.candidate)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(sdk = [35], qualifiers = "w480dp-h800dp")
    fun `奇数候補の末尾は操作できない空欄で上下の列と区切りを揃える`() {
        val view = CandidateStatusView(RuntimeEnvironment.getApplication())
        view.show(CandidateStatusPresentation("", menuItems = listOf(
            CandidateMenuItem('a', "上"), CandidateMenuItem('s', "下"), CandidateMenuItem('d', "最後"))))
        layout(view, 480)
        val upper = descendants(view).single { it.contentDescription == "上" }.parent as android.widget.LinearLayout
        val lower = descendants(view).single { it.contentDescription == "下" }.parent as android.widget.LinearLayout
        assertEquals(2, upper.childCount)
        assertEquals(2, lower.childCount)
        assertEquals(upper.showDividers, lower.showDividers)
        assertEquals(upper.dividerDrawable.intrinsicWidth, lower.dividerDrawable.intrinsicWidth)
        val blank = lower.getChildAt(1)
        assertEquals(upper.getChildAt(1).left, blank.left)
        assertEquals(upper.getChildAt(1).width, blank.width)
        assertFalse(blank.isClickable)
        assertFalse(blank.isLongClickable)
        assertFalse(blank.isFocusable)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, blank.importantForAccessibility)
        assertEquals(null, blank.contentDescription)
    }

    private fun pages(value: String): List<DetailPage> {
        val result = mutableListOf<DetailPage>()
        var offset = 0
        while (offset < value.length) {
            val page = CandidateTextBounds.page(value, offset)
            assertTrue(page.nextOffset > offset)
            result += page
            offset = page.nextOffset
        }
        return result
    }

    private fun detailPresentation(
        text: String,
        identity: CandidateDetailIdentity,
        sections: List<CandidateDetailSection>,
    ) = CandidateStatusPresentation(
        text = text,
        detailIdentity = identity,
        detailSections = sections,
        menuItems = listOf(CandidateMenuItem('a', "候補", sections.joinToString("\n") { it.value },
            CandidateTapTarget(1, 1, 0, identity, 0))),
        selectedMenuIndex = 0,
        selectedPreviewTruncated = true,
    )

    private fun descendants(view: View): List<View> = listOf(view) + if (view is android.view.ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun candidateTile(view: View) = descendants(view).first { it.isLongClickable }

    private fun key(code: Int, meta: Int = 0) = KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0, meta)

    private fun layout(view: CandidateStatusView, width: Int) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.AT_MOST))
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
    }

    private fun assertValidUtf16(value: String) {
        var index = 0
        while (index < value.length) {
            val char = value[index]
            if (Character.isHighSurrogate(char)) {
                assertTrue(index + 1 < value.length && Character.isLowSurrogate(value[index + 1]))
                index += 2
            } else {
                assertFalse(Character.isLowSurrogate(char))
                index++
            }
        }
    }
}
