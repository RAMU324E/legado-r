package io.legado.app.model.localBook

import io.legado.app.help.book.FootnoteText
import io.legado.app.help.book.RubyText
import org.jsoup.Jsoup
import org.jsoup.nodes.TextNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EpubDomHelperTest {

    @Test
    fun encodeCompositeRubyVariants() {
        // Multi-pair inline ruby
        val el1 = Jsoup.parseBodyFragment("<ruby>東<rt>とう</rt>京<rt>きょう</rt></ruby>").selectFirst("ruby")!!
        val parsed1 = RubyText.parse(EpubDomHelper.encodeRubyElement(el1))
        assertEquals("東京", parsed1.text)
        assertEquals(2, parsed1.spans.size)
        assertEquals("とう", parsed1.spans[0].ruby)
        assertEquals(0, parsed1.spans[0].start)
        assertEquals(1, parsed1.spans[0].end)
        assertEquals("きょう", parsed1.spans[1].ruby)
        assertEquals(1, parsed1.spans[1].start)
        assertEquals(2, parsed1.spans[1].end)

        // Ruby with okurigana
        val el2 = Jsoup.parseBodyFragment("<ruby>思<rt>おも</rt>い<rt></rt>出<rt>で</rt></ruby>").selectFirst("ruby")!!
        val parsed2 = RubyText.parse(EpubDomHelper.encodeRubyElement(el2))
        assertEquals("思い出", parsed2.text)
        assertEquals(2, parsed2.spans.size)
        assertEquals(0 to 1, parsed2.spans[0].start to parsed2.spans[0].end)
        assertEquals("おも", parsed2.spans[0].ruby)
        assertEquals(2 to 3, parsed2.spans[1].start to parsed2.spans[1].end)
        assertEquals("で", parsed2.spans[1].ruby)

        // Tabular HTML5 <rb>/<rt> with <rp>
        val el3 = Jsoup.parseBodyFragment(
            "<ruby><rb>日</rb><rb>本</rb><rp>(</rp><rt>に</rt><rt>ほん</rt><rp>)</rp></ruby>"
        ).selectFirst("ruby")!!
        val parsed3 = RubyText.parse(EpubDomHelper.encodeRubyElement(el3))
        assertEquals("日本", parsed3.text)
        assertEquals(2, parsed3.spans.size)
        assertEquals("に", parsed3.spans[0].ruby)
        assertEquals("ほん", parsed3.spans[1].ruby)

        // XHTML 1.1 <rbc>/<rtc>
        val el4 = Jsoup.parseBodyFragment(
            "<ruby><rbc><rb>魔</rb><rb>法</rb></rbc><rtc><rt>ま</rt><rt>ほう</rt></rtc></ruby>"
        ).selectFirst("ruby")!!
        val parsed4 = RubyText.parse(EpubDomHelper.encodeRubyElement(el4))
        assertEquals("魔法", parsed4.text)
        assertEquals(2, parsed4.spans.size)
        assertEquals("ま", parsed4.spans[0].ruby)
        assertEquals("ほう", parsed4.spans[1].ruby)
    }

    @Test
    fun extractBodyRangeUsesDomNotStringMatching() {
        val html = """
            <body>
              <div class="sec"><a id="ch1"></a><p class="same">第一章正文A</p></div>
              <div class="sec"><a id="ch2"></a><p class="same">第二章正文B</p></div>
              <div class="sec"><a id="ch3"></a><p class="same">第三章正文C</p></div>
            </body>
        """.trimIndent()
        val body = Jsoup.parse(html).body()
        val ch1 = EpubDomHelper.extractBodyRange(body, "ch1", "ch2")
        assertTrue(ch1.text().contains("第一章正文A"))
        assertFalse(ch1.text().contains("第二章正文B"))

        val ch2 = EpubDomHelper.extractBodyRange(body, "ch2", "ch3")
        assertFalse(ch2.text().contains("第一章正文A"))
        assertTrue(ch2.text().contains("第二章正文B"))
        assertFalse(ch2.text().contains("第三章正文C"))
    }

    @Test
    fun coverDetectionDoesNotSwallowStoryChapters() {
        val coverBody = Jsoup.parse("<body><div><img src=\"cover.jpg\"/></div></body>").body()
        assertTrue(EpubDomHelper.isCoverPage("OEBPS/Text/cover.xhtml", coverBody))
        assertTrue(EpubDomHelper.isCoverPage("titlepage.xhtml", coverBody))

        val storyBody = Jsoup.parse("<body><p>${"故事正文内容很长。".repeat(20)}</p></body>").body()
        assertFalse(EpubDomHelper.isCoverPage("OEBPS/Text/discovery.xhtml", storyBody))
        assertFalse(EpubDomHelper.isCoverPage("OEBPS/Text/cover.xhtml", storyBody))
    }

    @Test
    fun unescapeTextKeepingImgTags() {
        val input = "A &amp; B &lt;test&gt; &quot;hi&quot;\n<img src=\"images/a&amp;b.jpg\">\n&hellip;结束"
        val out = EpubDomHelper.unescapeTextKeepingImgTags(input)
        assertEquals("A & B <test> \"hi\"\n<img src=\"images/a&amp;b.jpg\">\n…结束", out)
    }

    @Test
    fun detectAndExtractOversizedXhtmlSubChapters() {
        val para = "<p>" + "这是一段很长的正文章节测试内容，用于验证超大单文件二次拆章。".repeat(40) + "</p>"
        val html = buildString {
            append("<body><div class=\"main\">")
            append("<p>").append("序言文字内容。".repeat(50)).append("</p>")
            append("<h2>第一章 启程</h2>").append(para.repeat(5))
            append("<h2>第二章 相遇</h2>").append(para.repeat(5))
            append("<p>第三章 决战</p>").append(para.repeat(5))
            append("</div></body>")
        }
        val body = Jsoup.parse(html).body()
        val subs = EpubDomHelper.detectOversizedSubChapters(body, minTextLength = 10_000)
        assertEquals(4, subs.size)
        assertEquals("卷首", subs[0].title)
        assertEquals("第一章 启程", subs[1].title)
        assertEquals("第二章 相遇", subs[2].title)
        assertEquals("第三章 决战", subs[3].title)

        val ch2 = EpubDomHelper.extractBlockIndexRange(body, subs[2].startBlockIndex, subs[2].endBlockIndex)
        assertTrue(ch2.text().contains("第二章 相遇"))
        assertFalse(ch2.text().contains("第一章 启程"))
        assertFalse(ch2.text().contains("第三章 决战"))
    }

    @Test
    fun nestedRubyAndSpecialNameAnchorDoNotBreak() {
        val nested = Jsoup.parseBodyFragment(
            "<ruby><rb><ruby>漢<rt>かん</rt></ruby>字</rb><rt>かんじ</rt></ruby>"
        ).selectFirst("ruby")!!
        val parsed = RubyText.parse(EpubDomHelper.encodeRubyElement(nested))
        assertEquals("漢字", parsed.text)
        assertFalse(parsed.text.contains('\uE000'))
        assertEquals(1, parsed.spans.size)
        assertEquals("かんじ", parsed.spans[0].ruby)

        val html = "<body><a name=\"sec[1]\"></a><p>第一段</p><a name=\"sec[2]\"></a><p>第二段</p></body>"
        val range = EpubDomHelper.extractBodyRange(Jsoup.parse(html).body(), "sec[1]", "sec[2]")
        assertTrue(range.text().contains("第一段"))
        assertFalse(range.text().contains("第二段"))
    }

    @Test
    fun resolveRelativeHrefPreservesPlusAndDecodesPercent() {
        assertEquals(
            "Images/illust+01 彩插.jpg",
            EpubDomHelper.resolveRelativeHref("Text/ch01.xhtml", "../Images/illust+01%20%E5%BD%A9%E6%8F%92.jpg")
        )
        assertEquals(
            "OEBPS/img/a+b.png",
            EpubDomHelper.resolveRelativeHref("OEBPS/text/p1.xhtml", "../img/a+b.png")
        )
        assertEquals(
            "images/cover+1.jpg",
            EpubDomHelper.decodeUriPath("images/cover+1.jpg")
        )
        assertEquals(
            "images/cover+1 2.jpg",
            EpubDomHelper.decodeUriPath("images/cover+1%202.jpg")
        )
    }

    @Test
    fun decodeDataImageUriHandlesInlineBase64() {
        // 1x1 PNG header bytes "PNG"
        val dataUri = "data:image/png;base64,iVBORw0K"
        val bytes = EpubDomHelper.decodeDataImageUri(dataUri)
        assertTrue(bytes != null && bytes.size == 6)
        assertEquals(0x89.toByte(), bytes!![0])
        assertEquals(null, EpubDomHelper.decodeDataImageUri("Images/normal.png"))
    }

    @Test
    fun footnoteTextEncodeAndParseRoundTrip() {
        val encoded = FootnoteText.encode(
            "[1]",
            "  第一段\uE003说明\uE004内容\uE005\r\n\r\n\r\n第二段说明。  "
        )
        assertTrue(FootnoteText.hasMarkers(encoded))
        assertFalse(encoded.contains('\n'))

        val parsed = FootnoteText.parse("正文${encoded}结束")
        assertEquals("正文[1]结束", parsed.text)
        assertEquals(1, parsed.spans.size)
        val span = parsed.spans[0]
        assertEquals(2, span.start)
        assertEquals(5, span.end)
        assertEquals("[1]", span.label)
        assertEquals("[1]", parsed.text.substring(span.start, span.end))
        assertEquals("第一段说明内容\n\n第二段说明。", span.content)

        // Blank label or content returns label without markers
        assertEquals("[2]", FootnoteText.encode("[2]", "   "))
        assertFalse(FootnoteText.hasMarkers(FootnoteText.encode("[2]", "   ")))
        assertEquals("", FootnoteText.encode("", "有效注释"))

        // Long content is capped cleanly at 2000 chars
        val longContent = "注".repeat(2500)
        val capped = FootnoteText.parse(FootnoteText.encode("[3]", longContent))
        assertEquals(2000, capped.spans.single().content.length)
    }

    @Test
    fun encodeFootnotesHandlesEpub3AsideAndRemovesBottomDuplicate() {
        val html = """
            <body>
              <p>这是一段正文<a epub:type="noteref" href="#fn1">[1]</a>，以及<a href="https://example.com#fn1">外链</a>。</p>
              <aside epub:type="footnote" id="fn1">
                <p>[1] 第一条注脚说明。</p>
                <p>第二段补充说明。</p>
              </aside>
            </body>
        """.trimIndent()
        val body = Jsoup.parse(html).body()
        EpubDomHelper.encodeFootnotes(body, "Text/ch01.xhtml")

        // Resolved <aside epub:type="footnote"> is removed from body
        assertEquals(0, body.select("aside").size)
        // External link remains untouched
        assertEquals(1, body.select("a[href=https://example.com#fn1]").size)

        val parsed = FootnoteText.parse(body.selectFirst("p")!!.text())
        assertEquals("这是一段正文[1]，以及外链。", parsed.text)
        assertEquals(1, parsed.spans.size)
        assertEquals("[1]", parsed.spans[0].label)
        assertEquals("第一条注脚说明。\n第二段补充说明。", parsed.spans[0].content)
        assertEquals("[1]", parsed.text.substring(parsed.spans[0].start, parsed.spans[0].end))
    }

    @Test
    fun encodeFootnotesHandlesEpub2SupLiAndStripsBacklink() {
        val html = """
            <body>
              <p>故事正文<sup id="ref-2"><a href="#note-2">②</a></sup>继续。</p>
              <ol class="footnotes">
                <li id="note-2">② 这是第二条EPUB2注脚。<a href="#ref-2">↩</a></li>
              </ol>
            </body>
        """.trimIndent()
        val body = Jsoup.parse(html).body()
        EpubDomHelper.encodeFootnotes(body, "Text/ch02.xhtml")

        // Wrapping <sup> containing only the footnote <a> is replaced cleanly
        assertEquals(0, body.select("sup").size)
        // Regular <li> is preserved (never risk deleting non-aside story nodes)
        assertEquals(1, body.select("li#note-2").size)

        val parsed = FootnoteText.parse(body.selectFirst("p")!!.text())
        assertEquals("故事正文②继续。", parsed.text)
        assertEquals(1, parsed.spans.size)
        assertEquals("②", parsed.spans[0].label)
        assertEquals("这是第二条EPUB2注脚。", parsed.spans[0].content)
    }

    @Test
    fun encodeFootnotesHandlesCrossFileAndDuokanIconAndFallbackSameDoc() {
        val externalDocs = mapOf(
            "Text/notes.xhtml" to Jsoup.parse(
                """
                <body>
                  <p><a id="fn3"></a>跨文件注释正文。<a href="ch01.xhtml#ref3">返回</a></p>
                </body>
                """.trimIndent()
            ).body()
        )
        val html = """
            <body>
              <p>跨文件测试<a id="ref3" epub:type="noteref" href="../Text/notes.xhtml#fn3">[3]</a>。</p>
              <p>多看图标<a class="duokan-footnote" href="#fn4"><img src="../Images/note.png"/></a>。</p>
              <aside epub:type="footnote" id="fn4"><p>多看注脚解释</p></aside>
            </body>
        """.trimIndent()
        val body = Jsoup.parse(html).body()
        EpubDomHelper.encodeFootnotes(
            doc = body,
            currentHref = "Text/ch01.xhtml",
            externalDocLoader = { resolved -> externalDocs[resolved] },
        )

        val paragraphs = body.select("p")
        val p1 = FootnoteText.parse(paragraphs[0].text())
        assertEquals("跨文件测试[3]。", p1.text)
        assertEquals(1, p1.spans.size)
        assertEquals("跨文件注释正文。", p1.spans[0].content)

        val p2 = FootnoteText.parse(paragraphs[1].text())
        assertEquals("多看图标[注]。", p2.text)
        assertEquals(1, p2.spans.size)
        assertEquals("[注]", p2.spans[0].label)
        assertEquals("多看注脚解释", p2.spans[0].content)
        assertEquals(0, body.select("aside").size)

        // Sliced chapter range still resolves <aside epub:type="footnote"> at bottom of full doc
        val multiChapter = Jsoup.parse(
            """
            <body>
              <div id="ch1"><p>第一章<a epub:type="noteref" href="#fn-bottom">[1]</a></p></div>
              <div id="ch2"><p>第二章</p></div>
              <aside epub:type="footnote" id="fn-bottom"><p>文末注脚</p></aside>
            </body>
            """.trimIndent()
        ).body()
        val sliced = EpubDomHelper.extractBodyRange(multiChapter, "ch1", "ch2")
        EpubDomHelper.encodeFootnotes(
            doc = sliced,
            currentHref = "Text/all.xhtml",
            fallbackSameDoc = multiChapter,
        )
        val slicedParsed = FootnoteText.parse(sliced.text())
        assertEquals("第一章[1]", slicedParsed.text)
        assertEquals(1, slicedParsed.spans.size)
        assertEquals("文末注脚", slicedParsed.spans[0].content)
    }

    @Test
    fun combinedRubyAndFootnoteInSameParagraphKeepExactIndices() {
        val html = """
            <body>
              <p>前往<ruby>東<rt>とう</rt>京<rt>きょう</rt></ruby>旅行<a epub:type="noteref" href="#fn1">[1]</a>与<ruby>魔法<rt>まほう</rt></ruby>学院<sup id="r2"><a href="#fn2">②</a></sup>。</p>
              <aside epub:type="footnote" id="fn1"><p>日本的首都。</p></aside>
              <aside epub:type="footnote" id="fn2"><p>虚构学院名称。<a href="#r2">↑</a></p></aside>
            </body>
        """.trimIndent()
        val body = Jsoup.parse(html).body()
        EpubDomHelper.encodeFootnotes(body, "Text/mixed.xhtml")
        body.select("ruby").forEach { rubyEl ->
            val encoded = EpubDomHelper.encodeRubyElement(rubyEl)
            if (encoded.isNotEmpty()) {
                rubyEl.replaceWith(TextNode(encoded))
            }
        }

        val combined = FootnoteText.parseCombined("　　" + body.selectFirst("p")!!.text())
        assertEquals("　　前往東京旅行[1]与魔法学院②。", combined.text)

        assertEquals(3, combined.rubySpans.size)
        assertEquals("東", combined.text.substring(combined.rubySpans[0].start, combined.rubySpans[0].end))
        assertEquals("とう", combined.rubySpans[0].ruby)
        assertEquals("京", combined.text.substring(combined.rubySpans[1].start, combined.rubySpans[1].end))
        assertEquals("きょう", combined.rubySpans[1].ruby)
        assertEquals("魔法", combined.text.substring(combined.rubySpans[2].start, combined.rubySpans[2].end))
        assertEquals("まほう", combined.rubySpans[2].ruby)

        assertEquals(2, combined.footnoteSpans.size)
        assertEquals("[1]", combined.text.substring(combined.footnoteSpans[0].start, combined.footnoteSpans[0].end))
        assertEquals("日本的首都。", combined.footnoteSpans[0].content)
        assertEquals("②", combined.text.substring(combined.footnoteSpans[1].start, combined.footnoteSpans[1].end))
        assertEquals("虚构学院名称。", combined.footnoteSpans[1].content)
    }

    @Test
    fun footnoteFragmentCssMetacharsAndEncodedNonAsciiIds() {
        val html = """
            <body>
              <p>甲<a epub:type="noteref" href="#fn:1.2[a]">[a]</a>乙<a epub:type="noteref" href="#%E6%B3%A81">[注1]</a>。</p>
              <aside epub:type="footnote" id="fn:1.2[a]"><p>带CSS元字符的注脚</p></aside>
              <aside epub:type="footnote" id="注1"><p>非ASCII编码ID注脚</p></aside>
            </body>
        """.trimIndent()
        val body = Jsoup.parse(html).body()
        EpubDomHelper.encodeFootnotes(body, "Text/meta.xhtml")

        assertEquals(0, body.select("aside").size)
        val parsed = FootnoteText.parse(body.selectFirst("p")!!.text())
        assertEquals("甲[a]乙[注1]。", parsed.text)
        assertEquals(2, parsed.spans.size)
        assertEquals("带CSS元字符的注脚", parsed.spans[0].content)
        assertEquals("非ASCII编码ID注脚", parsed.spans[1].content)
    }

    @Test
    fun footnoteBacklinksDoNotConvertStoryParagraphsIntoFootnotes() {
        val html = """
            <body>
              <p id="p1">故事第一段<sup id="ref1"><a href="#note-1">1</a></sup>，重要剧情。</p>
              <p id="p2">故事第二段<a epub:type="noteref" href="#note-2">2</a>，继续推进。</p>
              <ol>
                <li id="note-1">1) 第一条注脚。<a class="footnote-back" href="#p1">回到正文</a></li>
                <li id="note-2">2】第二条注脚。<a role="doc-backlink" href="#p2">返回段落</a></li>
              </ol>
            </body>
        """.trimIndent()
        val body = Jsoup.parse(html).body()
        EpubDomHelper.encodeFootnotes(body, "Text/backlink.xhtml")

        // Story paragraphs resolve footnotes cleanly with closing bracket delimiters stripped
        val p1 = FootnoteText.parse(body.getElementById("p1")!!.text())
        assertEquals("故事第一段1，重要剧情。", p1.text)
        assertEquals("第一条注脚。", p1.spans.single().content)

        val p2 = FootnoteText.parse(body.getElementById("p2")!!.text())
        assertEquals("故事第二段2，继续推进。", p2.text)
        assertEquals("第二条注脚。", p2.spans.single().content)

        // Backlinks inside <li> must NOT be turned into FootnoteText markers pointing at story paragraphs
        assertFalse(FootnoteText.hasMarkers(body.getElementById("note-1")!!.text()))
        assertFalse(FootnoteText.hasMarkers(body.getElementById("note-2")!!.text()))
    }

    @Test
    fun leadingLabelStrippingAndSharedDivEmptyAnchorAndNonAsideEpubType() {
        val html = """
            <body>
              <p>甲<sup><a href="#fn1">1</a></sup>乙<sup><a href="#fn2">1</a></sup>丙<sup><a href="#fn3">1</a></sup>丁<a href="#custom-note">[4]</a>。</p>
              <div class="shared-notes">
                <a id="fn1"></a>
                <p>1) 说明一</p>
                <a id="fn2"></a>
                <p>1】说明二</p>
                <a id="fn3"></a>
                <p>1998年出版的作品。</p>
              </div>
              <div epub:type="footnote" id="custom-note"><p>非aside语义注脚</p></div>
            </body>
        """.trimIndent()
        val body = Jsoup.parse(html).body()
        EpubDomHelper.encodeFootnotes(body, "Text/labels.xhtml")

        val parsed = FootnoteText.parse(body.selectFirst("p")!!.text())
        assertEquals("甲1乙1丙1丁[4]。", parsed.text)
        assertEquals(4, parsed.spans.size)
        assertEquals("说明一", parsed.spans[0].content)
        assertEquals("说明二", parsed.spans[1].content)
        assertEquals("1998年出版的作品。", parsed.spans[2].content)
        assertEquals("非aside语义注脚", parsed.spans[3].content)
        // Non-<aside> epub:type="footnote" container is recognized without being deleted from DOM
        assertTrue(body.getElementById("custom-note") != null)
    }

    @Test
    fun parseCombinedHandlesRubyInsideFootnoteAdjacentAndUnclosedMarkers() {
        val rubyInsideLabel = RubyText.encode("注", "ちゅう")
        val rubyInsideContent = "参照" + RubyText.encode("東京", "とうきょう") + "条目"
        val encodedFn = FootnoteText.encode(rubyInsideLabel, rubyInsideContent)
        val parsedEncoded = FootnoteText.parse(encodedFn)
        assertEquals("注", parsedEncoded.text)
        assertEquals("注", parsedEncoded.spans.single().label)
        assertEquals("参照東京条目", parsedEncoded.spans.single().content)
        assertFalse(parsedEncoded.spans.single().content.contains('\uE000'))

        // Raw footnote containing ruby markers + adjacent ruby + unclosed stray markers
        val raw = "\uE000未闭合" +
            RubyText.encode("星", "ほし") +
            "\uE003${RubyText.encode("①", "いち")}\uE004内容${RubyText.encode("月", "つき")}\uE005" +
            "\uE003孤立"
        val combined = FootnoteText.parseCombined(raw)
        assertEquals("\uE000未闭合星①\uE003孤立", combined.text)
        assertEquals(1, combined.rubySpans.size)
        assertEquals("星", combined.text.substring(combined.rubySpans[0].start, combined.rubySpans[0].end))
        assertEquals("ほし", combined.rubySpans[0].ruby)
        assertEquals(1, combined.footnoteSpans.size)
        assertEquals("①", combined.text.substring(combined.footnoteSpans[0].start, combined.footnoteSpans[0].end))
        assertEquals("①", combined.footnoteSpans[0].label)
        assertEquals("内容月", combined.footnoteSpans[0].content)
    }

    @Test
    fun resolveRelativeHrefNormalizesBackslashesAndQueryStrings() {
        assertEquals(
            "Notes/fn.xhtml",
            EpubDomHelper.resolveRelativeHref("Text\\ch01.xhtml", "..\\Notes\\fn.xhtml")
        )
        assertEquals(
            "OEBPS/Text/notes.xhtml",
            EpubDomHelper.resolveRelativeHref("OEBPS/Text/ch01.xhtml", "notes.xhtml?v=1#fn1")
        )
    }

    @Test
    fun footnoteMaskProtectsPayloadAcrossResegmentAndReplaceRules() {
        val fn1 = FootnoteText.encode("[1]", "注脚第一句。注脚第二句，包含数字12345。")
        val fn2 = FootnoteText.encode("[2]", "另一条注释：测试标点！")
        val original = "正文第一句。${fn1}正文第二句。${fn2}结束。"

        val masked = FootnoteText.mask(original)
        assertEquals(2, masked.tokens.size)
        assertFalse(masked.text.contains("注脚第一句"))
        assertFalse(masked.text.contains("12345"))

        // Simulate re-segmentation splitting after '。' and a regex replace rule stripping digits
        val transformed = masked.text
            .replace("。", "。\n")
            .replace(Regex("\\d+"), "")
        val restored = FootnoteText.unmask(transformed, masked.tokens)

        val paragraphs = restored.split('\n').filter { it.isNotBlank() }
        assertEquals(3, paragraphs.size)
        val p1 = FootnoteText.parse(paragraphs[1])
        assertEquals("[1]正文第二句。", p1.text)
        assertEquals("注脚第一句。注脚第二句，包含数字12345。", p1.spans.single().content)

        val p2 = FootnoteText.parse(paragraphs[2])
        assertEquals("[2]结束。", p2.text)
        assertEquals("另一条注释：测试标点！", p2.spans.single().content)

        // Zero-marker fast path returns original reference with empty tokens
        val plain = "普通正文段落"
        val noMask = FootnoteText.mask(plain)
        assertTrue(noMask.tokens.isEmpty())
        assertEquals(plain, FootnoteText.unmask(noMask.text, noMask.tokens))
    }
}
