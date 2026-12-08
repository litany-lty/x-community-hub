package com.xops.hub.assistant;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Built-in viral writing skills for X content creation, combining verified x-algorithm
 * (Phoenix + Home Mixer vm_ranker) engagement mechanics with humanizer-zh anti-AI-slop rules.
 */
public final class ViralWritingSkills {
    public static final String DEFAULT_SKILL_ID = "BREAKING_FLASH";
    private static final Pattern LIST_ITEM_PATTERN = Pattern.compile("(?m)^\\s*([1-9][.)、]|[•·\\-*])\\s+");
    private static final Pattern ACTIONABLE_KEYWORDS = Pattern.compile(
            "清单|步骤|教程|指南|工具集|checklist|workflow|how to|tips", Pattern.CASE_INSENSITIVE);
    private static final Pattern OPINION_KEYWORDS = Pattern.compile(
            "争议|反驳|真相|高估|低估|误区|分歧|伪命题|对比|为什么说|其实| vs ", Pattern.CASE_INSENSITIVE);

    public record SkillPreset(
            String id,
            String name,
            String badge,
            String summary,
            String targetLength,
            String structurePrompt
    ) { }

    private static final String SHARED_VIRAL_AND_HUMANIZER_KERNEL = """
            【底层流量传播、写作方法论及去 AI 味硬准则（必须严格执行）】
            1. 锁死具象读者与“认知差”（Useful —— 严禁当“课代表总结”或“通稿复述机”）：
               - 瞄准一个画面清晰的一线同行读者（如重度挂 Agent 跑仓库的开发者、自掏腰包买高阶订阅的实战用户），先判断他已经知道什么表象或存有什么误区，再判断他还缺哪块关键事实；全文只写这两者之间的“认知差”。
               - 严禁按“谁发布了什么 → 包含哪几点更新 → 意味着什么”平铺直叙复述！原帖与 `referenceContext`（外部网页摘录、一手素材、作者身份背景与热度信号）只是打信息差、撑起判断的弹药库，绝不是让你把原帖缩写一遍。
            2. 全篇只打透“一个可被反驳的主张” + 黄金前两行钩子（对齐 X 算法 Dwell 停留与展开率）：
               - 区分“宽泛话题（subject）”与“可反驳主张（claim）”：全篇围绕唯一一个核心判断展开，在前两行直接亮出切身利害、反直觉事实反差或非共识判断，允许同行合理反驳；一次只给读者留下一个立得住的新认知，不写成面面俱到的拼盘综述。
               - 首句禁止报菜名式官宣铺垫、名词定义、寒暄或“接下来让我们看看”式预告，也禁止照抄“多数人只盯着 X，其实真正的胜负手是 Y”这类固定八股开场。
            3. 具体可验证 + 真因果推进（Clear —— 拒绝伪论证与模糊空话）：
               - 宁具体勿笼统，可犯错但不可无法验证：论据必须落到具体机制、参数对比、触发边界或明确施事主体；严禁用“还不错、明显提升、表现亮眼、大幅优化”等模糊评价充当论据，严禁无出处的“研究表明 / 专家认为”借权威，也不要靠堆砌名人名言撑分量。
               - 检验句间真因果：警惕把两句无明确逻辑的碎片短句并排假装论证（中间必须经得起“因为 / 尽管 / 所以”的因果或转折连接检验）；每一段必须回答上一段的问题或为下一段铺垫，不靠空泛小标题硬撑结构。
            4. 深度信息差 + 说完即止的话题切口（X vm_ranker 权重：深度评论互评 5–75x、复制链接分享 20x、引用/私信转发与收藏 5–10x 远高于纯点赞 0.5x）：
               - 属于你的增量（Yours）：优先调取 `referenceContext` 与 `research` 挖出光看原帖意识不到的底层成本账、横向反差或隐含限制，亮出不骑墙的内行立场（若有不确定性或适用前提直接坦诚点明，正面回应最强反驳）。
               - 说完即止，拒憋金句：核心判断和证据砸实后，落在一个具体的路线取舍或现实边界上立刻停笔；严禁为了凑完整而复读总结、强凑三段式尾巴、硬憋煽情升华金句或追加“你怎么看？欢迎评论区留言”等低质提问。
            5. 复制粘贴删废话测试 + 口语朗读去 AI 味（humanizer-zh 准则）：
               - 复制粘贴测试：逐段自检“如果把具体产品/主角名字遮住，这段话能不能直接贴进别人写同类话题的推文里？”——能，就是万金油废话，必须删掉或改成具体事实。
               - 口语朗读检验：按平时跟同行吃午饭直聊的口吻写，短句利落、主语明确，避免连续三句句式雷同或层叠“的”字长定语，确保一口气顺畅读完不卡壳。
               - 严禁“这不仅是 X，更是 Y”假对比抬高语气；严禁“值得注意的是、总而言之、归根结底、毫无疑问、颠覆性、赋能、抓手、闭环、分水岭、开启新纪元、拭目以待”等套话；段落保持 1–3 句自然呼吸感，两段能讲透绝不硬拉长篇。
            6. 事实铁律：观点可以鲜明犀利，但所有具体事实、数字、日期、人物身份与技术细节必须严格取自提供的原帖与已核实研究材料（`research` 与 `referenceContext`），不编造任何未出现的数字、日期、内幕或作者亲测经历。
            """;

    private static final List<SkillPreset> PRESETS = List.of(
            new SkillPreset(
                    "BREAKING_FLASH",
                    "突发快评",
                    "快讯爆款",
                    "首句利害主张直入 + 不可替换的硬核证据反差 + 现实取舍收束，说完即止，抢占引用与高权评论",
                    "120–230 字",
                    """
                    【当前采用预置 Skill：突发重磅快评（建议篇幅约 120–230 汉字，两段能讲透绝不硬凑三段）】
                    - 开局直击利害（1 句）：不念官宣标题！直接把“谁做了什么”自然嵌进一个可被反驳的利害判断或牌桌冲击里，点破一线用户最在意的真变化。
                    - 硬核认知差支撑（1–3 句）：从深度研究资料与一手原帖中只抓 1–2 个过得了“复制粘贴测试”的具体机制、数字反差或成本账做论据，不用模糊赞美词，删光一切过渡废话。
                    - 干脆落点（1 句）：核心意思讲完即落在具体的迁移取舍或受冲击边界上停笔，不硬凑升华金句。
                    """
            ),
            new SkillPreset(
                    "DEEP_BREAKDOWN",
                    "深度拆解",
                    "高藏高转",
                    "单一核心主张切入认知差 + 因果链拆透底层账本 + 隐性边界，适合技术与商业深扒（拉满收藏与复制链接 20x 权重）",
                    "320–650 字",
                    """
                    【当前采用预置 Skill：深度拆解长文（建议篇幅约 320–650 汉字，紧扣单一主线，拒绝注水拉长）】
                    - 核心主张开场：针对重度从业者容易忽略的认知盲区，首句直接亮出全文唯一的核心论断（具体事实、数字或尖锐判断开局，禁止写摘要式导语或套用“多数人只盯着……其实……”模板句）。
                    - 因果递进拆解：结合深度研究外部摘录与一手素材，沿因果链拆透 2–3 个底层机制、真实成本账或横向对比；段与段必须环环相扣（上一段引出下一段），每点都有可核验细节支撑，不按原帖顺序复述、不靠空泛小标题拼凑清单。
                    - 隐性边界与代价：点明官方未主动强调的前提条件、适用边界或落地摩擦，立住内行可信度。
                    - 克制收束：回到最关键的一个具体工程/商业判断干脆收尾，说完即止，不做口号式总结或首尾呼应金句。
                    """
            ),
            new SkillPreset(
                    "SHARP_OPINION",
                    "犀利观点",
                    "高评论互动",
                    "鲜明可反驳主张 + 硬核事实反杀盲点 + 真实路线分界线，精准撬动 X 算法高权重深度回复（5–75x）",
                    "140–260 字",
                    """
                    【当前采用预置 Skill：犀利观点促评（建议篇幅约 140–260 汉字）】
                    - 首句立主张：直接给出明确、可被同行反驳的非共识判断（泼冷水、指出高估点或点破真正卡脖子的环节），不骑墙、不端水、不假谦虚。
                    - 证据刺破盲区：调取深度研究资料与原帖中的具体事实或量化指标，补齐完整因果链，一针见血指出流行看法漏掉了哪个关键变量（主动交代适用前提以挡住表面反驳）。
                    - 分界线停笔：最后一句落在行业真实存在的工程取舍或成本分界线上直接停住，激发不同场景的同行摆事实接话，绝不写反问讨评句。
                    """
            ),
            new SkillPreset(
                    "ACTIONABLE_LIST",
                    "干货清单",
                    "高收藏转化",
                    "具体卡点切入 + 过得了复制粘贴测试的去水分实操条目 + 翻车边界停笔，高收藏高转发转化",
                    "180–400 字",
                    """
                    【当前采用预置 Skill：结构化干货清单（建议篇幅约 180–400 汉字）】
                    - 首句锚定场景与痛点：禁止写“今天总结几个要点”；直接点明这组做法针对哪类具体任务、能避开什么真实大坑或省下什么成本。
                    - 高纯度条目主体：融合深度研究细节与原帖干货，用利落短条目（1. 2. 3. 或 ·）只列具体动作、关键参数或排坑判断；逐条过“复制粘贴测试”——凡是能搬进通用入门教材的废话一律剔除，有几条真增量就写几条，绝不凑数。
                    - 边界收尾：一句话交代最适用前提或最易翻车的边界条件即停，不加鸡汤总结。
                    """
            )
    );

    private static final Map<String, SkillPreset> BY_ID = PRESETS.stream()
            .collect(Collectors.toUnmodifiableMap(SkillPreset::id, Function.identity()));

    private ViralWritingSkills() {
    }

    public static List<SkillPreset> presets() {
        return PRESETS;
    }

    public static String normalizeId(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String upper = raw.strip().toUpperCase(Locale.ROOT);
        return BY_ID.containsKey(upper) ? upper : "";
    }

    public static SkillPreset resolveOrDefault(String raw) {
        String id = normalizeId(raw);
        return id.isEmpty() ? BY_ID.get(DEFAULT_SKILL_ID) : BY_ID.get(id);
    }

    public static String directiveFor(String rawSkillId) {
        String id = normalizeId(rawSkillId);
        if (id.isEmpty()) {
            return SHARED_VIRAL_AND_HUMANIZER_KERNEL;
        }
        SkillPreset skill = BY_ID.get(id);
        return SHARED_VIRAL_AND_HUMANIZER_KERNEL + "\n" + skill.structurePrompt();
    }

    /**
     * Zero-token deterministic recommendation of the best built-in viral writing skill
     * for a topic and its source materials. Always returns one of the 4 built-in IDs.
     */
    public static String recommendSkill(JsonNode topic, List<? extends JsonNode> materials) {
        List<String> topicParts = new ArrayList<>();
        if (topic != null) {
            appendIfNotBlank(topicParts, topic.path("title").asText(""));
            appendIfNotBlank(topicParts, topic.path("summary").asText(""));
            JsonNode tags = topic.path("tags");
            if (tags.isArray()) {
                for (JsonNode tag : tags) {
                    appendIfNotBlank(topicParts, tag.asText(""));
                }
            }
        }

        List<String> materialParts = new ArrayList<>();
        boolean hasArticle = false;
        boolean hasQuoteWithComment = false;
        int maxSingleMaterialLength = 0;
        if (materials != null) {
            for (JsonNode mat : materials) {
                if (mat == null || mat.isMissingNode() || mat.isNull()) continue;
                String text = mat.path("text").asText("").strip();
                String quotedText = mat.path("quotedText").asText("").strip();
                String articleText = mat.path("articleText").asText("").strip();
                String textStatus = mat.path("textStatus").asText("").toUpperCase(Locale.ROOT);
                String articleStatus = mat.path("articleTextStatus").asText("").toUpperCase(Locale.ROOT);
                if (!articleText.isBlank()
                        || "ARTICLE_FULL".equals(textStatus)
                        || "ARTICLE_PREVIEW".equals(textStatus)
                        || "FULL".equals(articleStatus)
                        || "PREVIEW".equals(articleStatus)) {
                    hasArticle = true;
                }
                if (!text.isBlank() && ("QUOTE".equalsIgnoreCase(mat.path("kind").asText(""))
                        || !quotedText.isBlank()
                        || !mat.path("quotedId").asText("").isBlank())) {
                    hasQuoteWithComment = true;
                }
                List<String> singleParts = new ArrayList<>();
                appendIfNotBlank(singleParts, text);
                appendIfNotBlank(singleParts, quotedText);
                appendIfNotBlank(singleParts, articleText);
                if (!singleParts.isEmpty()) {
                    String singleJoined = String.join("\n", singleParts);
                    maxSingleMaterialLength = Math.max(maxSingleMaterialLength, singleJoined.codePointCount(0, singleJoined.length()));
                    materialParts.add(singleJoined);
                }
            }
        }

        String topicBody = String.join("\n", topicParts);
        String materialsBody = String.join("\n", materialParts);
        String primaryBody = materialsBody.isBlank() ? topicBody : materialsBody;
        String allText = topicBody.isBlank() ? materialsBody
                : (materialsBody.isBlank() ? topicBody : topicBody + "\n" + materialsBody);

        // (a) Actionable list: >= 3 numbered/bulleted items or methodology keywords
        if (countMatches(LIST_ITEM_PATTERN, primaryBody) >= 3 || ACTIONABLE_KEYWORDS.matcher(allText).find()) {
            return "ACTIONABLE_LIST";
        }

        // (b) Deep breakdown: article text/status, long body (>= 420 chars), or high valueScore over reachScore
        int primaryLength = primaryBody.codePointCount(0, primaryBody.length());
        int valueScore = topic != null ? topic.path("valueScore").asInt(0) : 0;
        int reachScore = topic != null ? topic.path("reachScore").asInt(0) : 0;
        if (hasArticle
                || maxSingleMaterialLength >= 420
                || primaryLength >= 420
                || (valueScore >= 85 && (valueScore - reachScore) >= 12)) {
            return "DEEP_BREAKDOWN";
        }

        // (c) Sharp opinion: debate/contrast signals or quote post with author commentary
        if (OPINION_KEYWORDS.matcher(allText).find() || hasQuoteWithComment) {
            return "SHARP_OPINION";
        }

        // (d) Default: breaking flash
        return DEFAULT_SKILL_ID;
    }

    private static void appendIfNotBlank(List<String> target, String value) {
        if (value != null && !value.isBlank()) {
            target.add(value.strip());
        }
    }

    private static int countMatches(Pattern pattern, String text) {
        if (text == null || text.isBlank()) return 0;
        Matcher m = pattern.matcher(text);
        int count = 0;
        while (m.find()) {
            count++;
            if (count >= 3) return count;
        }
        return count;
    }
}
