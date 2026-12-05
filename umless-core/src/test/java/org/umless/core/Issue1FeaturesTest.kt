package org.umless.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.umless.api.CoreApi
import org.umless.coach.Metrics
import org.umless.coach.Prompts
import org.umless.llm.LlmClient

/** Issue #1 专项测试：繁简中文输出锁定、优先使用阿拉伯数字、术语表高召回低误报纠错（对齐桌面端 test_issue1_features.py） */
class Issue1FeaturesTest {
    @Before
    fun setUp() {
        TestEnv.setup()
    }

    @Test
    fun traditionalChineseConversionAndIdempotence() {
        val cases = listOf(
            "皇后在后面理发，发现头发很干净，干部在吃饼干。" to "皇后在後面理髮，發現頭髮很乾淨，幹部在吃餅乾。",
            "系统里的关系表和手表都在这里，距离十公里。" to "系統裡的關係表和手錶都在這裡，距離十公里。",
            "我明天去医院复查，恢复之后再答复你。" to "我明天去醫院複查，恢復之後再答覆你。",
            "我们在微信群里讨论起床时间，不要转成异体字。" to "我們在微信群裡討論起床時間，不要轉成異體字。",
            "萬里無雲的天空下，皇太后在看程式碼 useMemo。" to "萬里無雲的天空下，皇太后在看程式碼 useMemo。",
        )
        for ((src, expected) in cases) {
            val out = TextFix.convertChineseScript(src, "traditional")
            assertEquals(src, expected, out)
            assertEquals("$src (idempotent)", expected, TextFix.convertChineseScript(out, "traditional"))
        }
    }

    @Test
    fun simplifiedChineseConversionFromTwAndHkVariants() {
        val src = "系統裡的關係表、手錶與衞生間都在這裏，乾隆年間的乾清宮保存完好。"
        val out = TextFix.convertChineseScript(src, "simplified")
        assertEquals("系统里的关系表、手表与卫生间都在这里，乾隆年间的乾清宫保存完好。", out)
        assertEquals(out, TextFix.convertChineseScript(out, "simplified"))
    }

    @Test
    fun arabicNumeralsConversions() {
        val cases = listOf(
            "密码是一二三四五六，验证码零八二九" to "密码是123456，验证码0829",
            "电话是幺三八零零一三八零零零" to "电话是13800138000",
            "一共准备了三个方案，二十五页文档，预算两万五千元" to "一共准备了3个方案，25页文档，预算25000元",
            "第一点是预算，第二点是排期，第十二章已写完" to "第1点是预算，第2点是排期，第12章已写完",
            "准确率从百分之七十二提升到百分之九十八点五，快了三点五倍" to "准确率从72%提升到98.5%，快了3.5倍",
            "二零二六年十月十二日下午三点半在三楼三零二室开会" to "2026年10月12日下午3点半在3楼302室开会",
            "下午三点零五分开始，大约十分钟结束" to "下午3点05分开始，大约10分钟结束",
            "一、二、三，开始测试" to "1、2、3，开始测试",
            "早餐花了三块五，身高一米八，月薪一万二" to "早餐花了3块5，身高1米8，月薪12000",
            "八零后和零零后都在用" to "80后和00后都在用",
            "全球用户超过三十亿人，达成百分之百覆盖" to "全球用户超过3000000000人，达成100%覆盖",
        )
        for ((src, expected) in cases) {
            val out = TextFix.convertChineseNumerals(src)
            assertEquals(src, expected, out)
            assertEquals("$src (idempotent)", expected, TextFix.convertChineseNumerals(out))
        }
    }

    @Test
    fun arabicNumeralsNeverCorruptIdiomsAndFixedWords() {
        val unchanged = listOf(
            "我们一定要一起去统一一下这个零散的方案，万一有问题一般也能一直改。",
            "一模一样的设计，不要三心二意，也别搞得五花八门、乱七八糟。",
            "千方百计做到万无一失，百里挑一的方案，千万不要大意。",
            "下周三或星期五开会，大年初一放假，正月和腊月最忙。",
            "大概两三天能好，挑三四个重点、五六十条数据，三五天后再看一看、试一试。",
            "第一时间同步给第三方，我一个人晚一点再进一步优化一部分代码，十分感谢。",
            "他八成是忘了，零零散散记了一些，我们一一对应核查。",
        )
        for (s in unchanged) {
            assertEquals(s, s, TextFix.convertChineseNumerals(s))
        }
    }

    @Test
    fun glossaryTermsProtectedFromNumeralConversion() {
        val out = TextFix.formatOutput(
            "买了三包三只松鼠和两瓶五粮液，手机是一加",
            glossary = listOf("三只松鼠", "五粮液", "一加"),
            arabicNumerals = true,
        )
        assertEquals("买了3包三只松鼠和2瓶五粮液，手机是一加", out)
    }

    @Test
    fun glossaryHighRecallTriggers() {
        val cases = listOf(
            Triple(
                "我在 GIT HUB 和 git-hub 上看 VSCODE 与 NODE JS，还有 use_memo",
                listOf("GitHub", "VS Code", "Node.js", "useMemo"),
                "我在 GitHub 和 GitHub 上看 VS Code 与 Node.js，还有 useMemo",
            ),
            Triple(
                "今天用 CLOUD COD 和 get hub 调 kubernetis",
                listOf("Claude Code", "GitHub", "Kubernetes"),
                "今天用 Claude Code 和 GitHub 调 Kubernetes",
            ),
            Triple(
                "用派 torch 和迪普 seek 跑模型，再用克劳德 code 改脚本",
                listOf("PyTorch", "DeepSeek", "Claude Code"),
                "用PyTorch 和DeepSeek 跑模型，再用Claude Code 改脚本",
            ),
            Triple(
                "磁表和尺表的纠错，还有题示词、提示尺、通意千问、密等性、路棒性、努棒性",
                listOf("词表", "提示词", "通义千问", "幂等性", "鲁棒性"),
                "词表和词表的纠错，还有提示词、提示词、通义千问、幂等性、鲁棒性、鲁棒性",
            ),
            Triple(
                "台机店和磁表都已经加进去了",
                listOf("台積電", "詞表"),
                "台積電和詞表都已经加进去了",
            ),
            Triple(
                "把克劳德和威信接口连起来",
                listOf("克劳德 -> Claude", "威信 => 微信"),
                "把Claude和微信接口连起来",
            ),
        )
        for ((src, glossary, expected) in cases) {
            val out = TextFix.applyGlossary(src, glossary)
            assertEquals(src, expected, out)
            assertEquals("$src (idempotent)", expected, TextFix.applyGlossary(out, glossary))
        }
    }

    @Test
    fun glossaryAvoidsFalsePositives() {
        val text = "We saw two pythons, get her some water, 看 code 和跑 torch 脚本，这是事实，全力以赴试试。"
        val glossary = listOf("Python", "GitHub", "Claude Code", "PyTorch", "浙师", "时事", "权立")
        assertEquals(text, TextFix.applyGlossary(text, glossary))
    }

    @Test
    fun supplementaryEmojiAndExtBSurrogateSafety() {
        val src = "😀 买了三个磁表方案，在 get hub 发布 𠮷！"
        val out = TextFix.formatOutput(
            src,
            glossary = listOf("GitHub", "詞表"),
            chineseScript = "traditional",
            arabicNumerals = true,
        )
        assertEquals("😀 買了3個詞表方案，在 GitHub 發佈 𠮷！", out)
        assertEquals(out, TextFix.formatOutput(out, listOf("GitHub", "詞表"), "traditional", true))
    }

    @Test
    fun polishAndFallbackEnforceScriptNumeralsAndGlossary(): Unit = runBlocking {
        UmlessConfig.savePatch(buildJsonObject {
            put("llm", buildJsonObject {
                put("enabled", true)
                put("base_url", "https://llm.example/v1")
                put("model", "m1")
            })
            put("polish", buildJsonObject {
                put("chinese_script", "traditional")
                put("arabic_numerals", true)
            })
            put("glossary", buildJsonObject {
                put("terms", JsonArray(listOf("Claude Code", "詞表", "台積電").map(::JsonPrimitive)))
            })
        })

        // 1) LLM 开启，且小模型回复仍漏了简体字、中文数字和未规范的术语大小写
        val fake = FakeLlm { _, _ -> FakeLlm.content("我在 claude code 里准备了三个磁表方案，准确率百分之九十五，台积电也在用。") }
        LlmClient.transport = fake
        val polished = Polish.polish("嗯我在 CLOUD COD 里准备了三个磁表方案准确率百分之九十五台积电也在用", "default", "moderate")
        assertEquals("我在 Claude Code 裡準備了3個詞表方案，準確率95%，台積電也在用。", polished)

        val msgs = fake.requests.single().second!!["messages"] as JsonArray
        val sysPrompt = ((msgs[0] as JsonObject)["content"] as JsonPrimitive).content
        val userMsg = ((msgs[1] as JsonObject)["content"] as JsonPrimitive).content
        assertTrue(sysPrompt.contains("輸出字體：繁體中文"))
        assertTrue(sysPrompt.contains("优先使用阿拉伯数字"))
        assertTrue(sysPrompt.contains("术语表（最高优先级纠错）"))
        assertTrue(userMsg.contains("Claude Code") && userMsg.contains("詞表"))

        // 2) LLM 报错 / 超时 / 关闭时的本地确定性兜底
        assertEquals("嗯準備了3個詞表方案，密碼123456", Polish.formatFallback("嗯准备了三个磁表方案，密码一二三四五六"))

        // 3) test_llm 同样遵循当前简繁、数字与术语表配置
        val testRes = CoreApi.testLlm(null)
        assertEquals(JsonPrimitive(true), testRes["ok"])
        assertEquals(
            JsonPrimitive("我在 Claude Code 裡準備了3個詞表方案，準確率95%，台積電也在用。"),
            testRes["output"],
        )

        // 4) LLM 关闭后 polish 返回 null，formatFallback 照常生效
        UmlessConfig.savePatch(buildJsonObject { put("llm", buildJsonObject { put("enabled", false) }) })
        assertNull(Polish.polish("设置固定的提示词，测试二十五次", "default", "moderate"))
        assertEquals("設置固定的提示詞，測試25次", Polish.formatFallback("设置固定的提示词，测试二十五次"))
    }

    @Test
    fun metricsAccurateWhenRawSimplifiedAndPolishedTraditional() {
        val raw = "嗯，我觉得这个方案其实挺好的，然后那个文件我已经发给你了。"
        val tradPolished = TextFix.convertChineseScript("我觉得这个方案其实挺好的，那个文件我已经发给你了。", "traditional")
        val m = Metrics.analyze(raw, tradPolished, durationS = 5.0)
        assertEquals(mapOf("嗯" to 1, "然后" to 1), m.fillers)
        assertEquals(2, m.fillerCount)
        assertEquals(0, m.correctionCount)
        assertEquals(0, m.repeatCount)
    }

    @Test
    fun buildMessagesOptionalClauses() {
        val base = Prompts.buildMessages("你好", emptyList())[0].content
        assertTrue(!base.contains("输出字体") && !base.contains("輸出字體"))
        assertTrue(!base.contains("阿拉伯数字"))
        assertTrue(!base.contains("术语表（最高优先级纠错）"))

        val trad = Prompts.buildMessages(
            "你好",
            listOf("磁表 -> 詞表", "GitHub"),
            scene = "code",
            intensity = "faithful",
            chineseScript = "traditional",
            arabicNumerals = true,
        )[0].content
        assertTrue(trad.contains(Spec.text("prompts/script_traditional.txt")))
        assertTrue(trad.contains(Spec.text("prompts/numerals_arabic.txt")))
        assertTrue(trad.contains("詞表（误识：磁表）、GitHub"))
    }
}
