package com.voxengine.reader

/** Quote classification shared by local casting and the AI request planner. */
internal object DialogueCues {
    private val noise = Regex(
        """(?:砰|啪|咚|轰|隆|哐|铮|锵|叮|当|铛|咣|嘭|嗖|咔嚓|咔哒|哗啦|噗通|嘀嗒|滴答|哒哒|嗡嗡|咯吱|喀嚓)++"""
    )
    private val title = Regex("""(?:第[零一二三四五六七八九十百千\d]+[章节回].*|.{1,10}(?:之位|灵位|牌位|神位|墓碑|之墓|仙帝|尊者|天尊|仙尊|神君|真君|大帝|心法|剑谱|剑诀|仙令))""")
    private val namedBefore = Regex("""(?:名为|名叫|题为|称为|所谓|书名|曲名|牌匾|牌位|标题|刻着|刻有|写着|写有|题写|题字|唤作|号称|这首|那首|一曲)[：:\s]*$""")
    private val namedAfter = Regex("""^(?:[这那一二三四五六七八九十两几数个]+[字词]|一[书曲文]|(?:这[种个一]|的)(?:名字|称号|含义|牌位|说法|字样|用法)|为名)""")
    private val inscription = Regex("""(?:牌位|灵位|神位|匾额|牌匾|碑文|墓碑|石碑|铭牌|招牌|标牌|告示牌|纪念碑|墓志铭)""")
    private val inscriptionIntro = Regex("""(?:上|中|正面|背面|正中)?(?:的|[刻写题][着有]?)?(?:文字|字样|字迹)?[：:。.\s]*""")
    private val reading = Regex("""(?:默念|默读|念着|读着|读到|念道|读道|看清)[，,：:\s]*$""")
    private val inscriptionText = Regex("""(?:[\p{L}\p{N}· -]{11,80}|[\p{L}\p{N}·]{1,16}(?:[，,、][\p{L}\p{N}·]{1,16}){2,12})""")
    private val speechCue = Regex("""(?:说|道|问|答|喊|叫|喝|想|念|开口|嘀咕|低语|思忖|琢磨)[，,：:\s]*$""")
    private val postCue = Regex("""^[^，。！？“”「」『』]{0,14}(?:说|道|问|答|喊|叫|开口|心想|暗想|思忖)""")
    private val term = Regex("""(?:[江池潭海湖溪井泉河山雨露清污]水|.{0,3}(?:剑法|功法|灵气|真气|符箓|法诀|灵石|丹药|仙草|秘境))""")
    private val reply = Regex("""(?:好[啊吧的了呀嘛]?|没事|可以|知道了|再?等等|站住|小心|谢谢|多谢|是的|不是|不要|真的|再见|明白|没错|走吧|走了|到了|对不起|怎么.*|什么.*|为何.*|[我你他她您谁别不去来对是嗯哦喂快请].*|.*[吗呢吧呀啊啦哦哇嘛了])""")
    private val thoughtText = Regex("""^(?:我所思[，,、]我所念[，,、]我所求|(?:不[，,])?我在(?:瞎想|胡思乱想|想些?什么)|我心里(?:暗想|想着))""")
    val thoughtCue = Regex("""(?:心想|心道|暗道|想道|暗想|心说|暗自(?:思忖|琢磨|想道?|嘀咕)|(?:心中|心里|内心)(?:暗自|暗暗|暗|默默)?(?:想道?|说道?|思忖|念叨|默念|嘀咕|盘算|琢磨))[，,：:\s]*$""")
    private val bridge = Regex("""(?:说道?|笑道|道|开口道?|接着说|继续说|补充道|续道)[，,：:\s]*$""")
    private val switched = Regex("""(?:说完|话音|看向|看着|望向|对着|转向|打断|问道|答道|插嘴|反驳|回应|接话|抢|却|而[他她]|随后|另一|[。！？!?])""")
    private val leadIn = Regex("""^(?:其实|不过|但是|之后|可是|只是|所以|然而|而且|也就是说|还有|那么)[。…，,、.]*$""")

    fun inner(quote: String): String = quote.trim { it in "“”「」『』‘’\"'" || it.isWhitespace() }

    fun isSound(quote: String): Boolean {
        val body = inner(quote).trim { it in "！!。.…—～~，,、" || it.isWhitespace() }
        return body.length in 1..64 && noise.matches(body)
    }

    fun isReference(
        line: String, start: Int, end: Int, previousLine: String? = null, nextLine: String? = null,
    ): Boolean {
        val before = line.substring(maxOf(0, start - 32), start).trimEnd()
        val after = line.substring(end, minOf(line.length, end + 32)).trimStart()
        val lead = before.ifEmpty { previousLine.orEmpty().takeLast(32) }
        val tail = after.ifEmpty { nextLine.orEmpty().take(32) }
        if (namedBefore.containsMatchIn(lead) || namedAfter.containsMatchIn(after)) return true
        val body = inner(line.substring(start, end))
        // Require nearby written matter for long titles or lists. An ordinary spoken sentence
        // near a sign, especially a short reply or a greeting, still belongs to the dialogue.
        if (inscriptionText.matches(body) && !postCue.containsMatchIn(after)) {
            val anchor = inscription.findAll(lead).lastOrNull()
            if (anchor != null && inscriptionIntro.matches(lead.substring(anchor.range.last + 1))) return true
            if (reading.containsMatchIn(lead) &&
                (anchor != null || inscription.containsMatchIn(previousLine.orEmpty().takeLast(48)))) return true
        }
        if (speechCue.containsMatchIn(lead) || postCue.containsMatchIn(tail)) return false
        if (title.matches(body.trimEnd('？', '?'))) return true
        if (body.length !in 2..12 || body.any { it !in '\u4e00'..'\u9fff' } || reply.matches(body) ||
            leadIn.matches(body) || isSound(quote = body)) return false
        if (before.isNotEmpty() && after.isNotEmpty() && before.last() in '\u4e00'..'\u9fff' &&
            after.first() in '\u4e00'..'\u9fff') return true
        if (body.length > 5) return false
        // Length alone cannot distinguish a term from a short reply or a call for help.
        if (term.matches(body)) return true
        if (before.endsWith('》') || before.endsWith('】') || after.startsWith('《') || after.startsWith('【')) return true
        if (before.lastOrNull() in closing || after.firstOrNull() in opening) return false
        return before.endsWith('的') || after.startsWith('的')
    }

    private val closing = setOf('”', '’', '」', '』', '"', '\'')
    private val opening = setOf('“', '‘', '「', '『', '"', '\'')

    // Only use structural cues for a new identity. A book's own names and aliases take priority.
    enum class Description { Individual, Collective }

    private const val CLASSIFIER = """(?:(?:这|那|另(?:外)?|某)?[一二三四五六七八九十百千万两几数\d]{1,6}|这|那|另|某|各|诸|众)[位名个]"""
    val classifierBeforeName = Regex(CLASSIFIER + "$")
    private val leadingClassifier = Regex("^" + CLASSIFIER)
    private val singlePerson = Regex("""(?:另(?:外)?|这|那|某)?[一1]?[位名个]""")
    private val collective = Regex("""^(?:[某这那有]些|[一这那][群众批队帮]|若干|诸多|众多|众人|群杂|大家)|们$""")
    private val rankAndOccupation = Regex(
        """[\u4e00-\u9fff\d]{1,8}(?:境界?|阶|级|品|段|等|届)[\u4e00-\u9fff]{0,5}(?:长老|弟子|师|官|员|生|士|兵|将|长|工|者)"""
    )

    fun describeSpeaker(name: String): Description? {
        if (collective.containsMatchIn(name)) return Description.Collective
        val quantity = leadingClassifier.find(name)?.value
        if (quantity != null) {
            return if (singlePerson.matches(quantity)) Description.Individual else Description.Collective
        }
        if (name == "路人" || name.startsWith("某") || name.startsWith("不知名的") ||
            rankAndOccupation.matches(name)) return Description.Individual
        return null
    }

    fun isThought(quote: String): Boolean = thoughtText.containsMatchIn(inner(quote))

    fun linksHalves(quote: String, between: String): Boolean {
        if (between.isBlank() || between.length > 48 || !bridge.containsMatchIn(between) ||
            switched.containsMatchIn(between)) return false
        val body = inner(quote)
        if (body.any { it in "？?！!" }) return false
        return leadIn.matches(body) || body.lastOrNull() in setOf('，', ',', '—', '…') ||
            "接着说" in between || "继续说" in between || "续道" in between
    }

    fun isMonologue(quote: String): Boolean {
        val body = inner(quote)
        return body.length >= 45 && body.none { it in "？?！!" }
    }
}
