package dev.lacia.core.common

/**
 * What the assistant says, in the language the user just used.
 *
 * Speech has no place to put a locale switcher, and a Chinese question answered in English is
 * worse than useless. So the language follows the utterance: [forText] decides once per turn and
 * every reply for that turn comes from the same [Phrases].
 *
 * Everything user-facing goes through here. If you find yourself typing a quoted sentence in a
 * skill or an engine, it belongs in this file instead.
 */
interface Phrases {

    val languageTag: String

    /** "Timer set for 5 minutes." / "好的，计时五分钟。" */
    fun timerSet(duration: String): String

    fun timerDone(duration: String): String

    fun clockTime(time: String): String

    fun clockDate(date: String): String

    /** "Opening Discord." / "正在打开Discord。" */
    fun openingApp(app: String): String

    /** "I could not find an app called Discord." / "找不到叫Discord的应用。" */
    fun appNotFound(app: String): String

    /** "Let me control the phone to ...? Say yes to continue." */
    fun confirmPhoneControl(request: String): String

    /** "I heard \"chrom\". Did you mean Chrome?" */
    fun didYouMean(heard: String, candidates: String): String

    /** "I could not find an app called X. Which app did you mean?" */
    fun whichApp(heard: String): String

    /** "Yes?" / "在，什么事？" — the answer to the wake phrase, before anything is heard. */
    fun wakeAck(): String

    /** "Okay, working on it." / "好的，这就来。" — spoken before a long task begins. */
    fun workingOnIt(): String

    /** "Still on it; a few more steps." / "还在做，还有几步。" — the long-task progress notice. */
    fun stillWorking(): String

    /** "That didn't work; trying another way." / "没成功，换个办法再试。" */
    fun tryingAnotherWay(): String

    fun cancelled(): String

    /** Used when neither the grammar nor an LLM could handle the request. */
    fun unhandled(): String

    /** [reason] is a short cause, not a sentence fragment the caller has to conjugate. */
    fun failed(reason: String): String

    fun nothingHeard(): String

    /**
     * Spoken when the voice does not match the one enrolled on this phone.
     *
     * The sentence has to say what happened without sounding like a malfunction: the assistant
     * worked, it declined.
     */
    fun voiceNotRecognised(): String

    fun noMicrophone(cause: String): String

    /**
     * Spoken when the voice WAS recognised but that voiceprint may not act on the phone.
     * Distinct from [voiceNotRecognised]: the gate knows who is speaking and refuses on policy,
     * not on identity.
     */
    fun voiceNotPermitted(): String

    /** Asks what to call the voiceprint the next recordings will become. */
    fun voiceEnrollAskName(): String

    /** "Recording 1 of 3. Say anything." */
    fun voiceEnrollSay(n: Int, total: Int): String

    /** "Voice “Alice” enrolled." */
    fun voiceEnrollDone(name: String): String

    fun voiceEnrollFailed(reason: String): String

    /** Human form of a duration, e.g. "5 minutes" / "五分钟". */
    fun durationText(durationMs: Long): String

    companion object {
        val english: Phrases = EnglishPhrases
        val chinese: Phrases = ChinesePhrases
        val traditional: Phrases = TraditionalChinesePhrases
        val japanese: Phrases = JapanesePhrases
        val korean: Phrases = KoreanPhrases

        fun forText(text: String): Phrases = if (containsCjk(text)) chinese else english

        fun containsCjk(text: String): Boolean = text.any { it.isCjk() }

        /**
         * The assistant-reply lock, by the preferred-language tags the settings screen offers.
         * 粤语 speech is served with traditional written Chinese: the TTS reads it, and the
         * model-directed replies are written traditional as well. Unknown tags return null so
         * the caller falls back to the per-utterance choice rather than a guess.
         */
        fun forTag(tag: String): Phrases? = when (tag.lowercase()) {
            "en" -> english
            "ja" -> japanese
            "ko" -> korean
            "zh-hans" -> chinese
            "zh-hant", "yue" -> traditional
            else -> null
        }
    }
}

internal fun Char.isCjk(): Boolean =
    this in '\u3400'..'\u4DBF' || this in '\u4E00'..'\u9FFF' || this in '\uF900'..'\uFAFF'

internal object EnglishPhrases : Phrases {
    override val languageTag: String = "en"

    override fun timerSet(duration: String) = "Timer set for $duration."
    override fun timerDone(duration: String) = "Your $duration timer is done."
    override fun clockTime(time: String) = "It's $time."
    override fun clockDate(date: String) = "It's $date."
    override fun openingApp(app: String) = "Opening $app."
    override fun appNotFound(app: String) = "I could not find an app called $app."
    override fun wakeAck() = "Yes?"
    override fun workingOnIt() = "Okay, working on it."
    override fun stillWorking() = "Still on it; a few more steps."
    override fun tryingAnotherWay() = "That didn't work; trying another way."
    override fun confirmPhoneControl(request: String) = "Let me control the phone to $request. Say yes to continue."
    override fun didYouMean(heard: String, candidates: String) = "I heard \"$heard\". Did you mean $candidates?"
    override fun whichApp(heard: String) = "I could not find an app called $heard. Which app did you mean?"
    override fun cancelled() = "Okay, cancelled."
    override fun unhandled() = "I cannot do that yet."
    override fun failed(reason: String) = "Sorry, $reason."
    override fun nothingHeard() = "I did not hear anything."
    override fun voiceNotRecognised() =
        "That does not sound like the voice enrolled on this phone, so I will not act on it."
    override fun noMicrophone(cause: String) = "The microphone failed: $cause"
    override fun voiceNotPermitted() =
        "That voice is not allowed to control the phone."
    override fun voiceEnrollAskName() =
        "What should I call this voice? Say one name."
    override fun voiceEnrollSay(n: Int, total: Int) =
        "Recording $n of $total. Say anything."
    override fun voiceEnrollDone(name: String) =
        "Voice $name is enrolled."
    override fun voiceEnrollFailed(reason: String) =
        "The voice enrollment failed: $reason"

    override fun durationText(durationMs: Long): String {
        val totalMinutes = durationMs / 60_000
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        val seconds = (durationMs % 60_000) / 1_000

        return when {
            hours > 0 && minutes > 0 -> "${plural(hours, "hour")} ${plural(minutes, "minute")}"
            hours > 0 -> plural(hours, "hour")
            totalMinutes > 0 && seconds > 0 -> "${plural(totalMinutes, "minute")} ${plural(seconds, "second")}"
            totalMinutes > 0 -> plural(totalMinutes, "minute")
            else -> plural(seconds.coerceAtLeast(1), "second")
        }
    }

    private fun plural(value: Long, unit: String) = if (value == 1L) "$value $unit" else "$value ${unit}s"
}

internal object ChinesePhrases : Phrases {
    override val languageTag: String = "zh"

    override fun timerSet(duration: String) = "好的，计时$duration。"
    override fun timerDone(duration: String) = "${duration}的计时结束了。"
    override fun clockTime(time: String) = "现在是$time。"
    override fun clockDate(date: String) = "今天是$date。"
    override fun openingApp(app: String) = "正在打开${app}。"
    override fun appNotFound(app: String) = "找不到叫${app}的应用。"
    override fun wakeAck() = "在，什么事？"
    override fun workingOnIt() = "好的，这就来。"
    override fun stillWorking() = "还在做，还有几步。"
    override fun tryingAnotherWay() = "没成功，换个办法再试。"
    override fun confirmPhoneControl(request: String) = "要我操作手机${request}吗？说“是”继续。"
    override fun didYouMean(heard: String, candidates: String) = "我听到的是“$heard”，你是指${candidates}吗？"
    override fun whichApp(heard: String) = "找不到叫${heard}的应用。你是指哪个应用？"
    override fun cancelled() = "好的，已取消。"
    override fun unhandled() = "这个我还不会。"
    override fun failed(reason: String) = "抱歉，$reason。"
    override fun nothingHeard() = "我没有听到声音。"
    override fun voiceNotRecognised() = "这个声音和这台手机上录入的不一样，我不会照做。"
    override fun noMicrophone(cause: String) = "麦克风出错了：$cause"
    override fun voiceNotPermitted() = "这个声纹没有操作手机的权限，我不会照做。"
    override fun voiceEnrollAskName() = "这个声纹叫什么名字？说一个名字。"
    override fun voiceEnrollSay(n: Int, total: Int) = "开始录第${n}段，一共${total}段。随便说一句话。"
    override fun voiceEnrollDone(name: String) = "声纹“$name”已录入。"
    override fun voiceEnrollFailed(reason: String) = "声纹录入失败：$reason。"

    override fun durationText(durationMs: Long): String {
        val totalMinutes = durationMs / 60_000
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        val seconds = (durationMs % 60_000) / 1_000

        // Digits rather than 汉字 numerals: both are read correctly by TTS, and digits cannot be
        // misparsed by a human skimming the debug screen.
        return when {
            hours > 0 && minutes > 0 -> "${hours}小时${minutes}分钟"
            hours > 0 -> "${hours}小时"
            totalMinutes > 0 && seconds > 0 -> "${totalMinutes}分钟${seconds}秒"
            totalMinutes > 0 -> "${totalMinutes}分钟"
            else -> "${seconds.coerceAtLeast(1)}秒"
        }
    }
}


internal object TraditionalChinesePhrases : Phrases {
    override val languageTag: String = "zh-Hant"

    override fun timerSet(duration: String) = "好的，計時$duration。"
    override fun timerDone(duration: String) = "${duration}的計時結束了。"
    override fun clockTime(time: String) = "現在是$time。"
    override fun clockDate(date: String) = "今天是$date。"
    override fun openingApp(app: String) = "正在打開${app}。"
    override fun appNotFound(app: String) = "找不到叫${app}的應用。"
    override fun wakeAck() = "在，什麼事？"
    override fun workingOnIt() = "好的，這就來。"
    override fun stillWorking() = "還在做，還有幾步。"
    override fun tryingAnotherWay() = "沒成功，換個辦法再試。"
    override fun confirmPhoneControl(request: String) = "要我操作手機${request}嗎？說「是」繼續。"
    override fun didYouMean(heard: String, candidates: String) = "我聽到的是「$heard」，你是指${candidates}嗎？"
    override fun whichApp(heard: String) = "找不到叫${heard}的應用。你是指哪個應用？"
    override fun cancelled() = "好的，已取消。"
    override fun unhandled() = "這個我還不會。"
    override fun failed(reason: String) = "抱歉，$reason。"
    override fun nothingHeard() = "我沒有聽到聲音。"
    override fun voiceNotRecognised() = "這個聲音和這台手機上錄入的不一樣，我不會照做。"
    override fun noMicrophone(cause: String) = "麥克風出錯了：$cause"
    override fun voiceNotPermitted() = "這個聲紋沒有操作手機的權限，我不會照做。"
    override fun voiceEnrollAskName() = "這個聲紋叫什麼名字？說一個名字。"
    override fun voiceEnrollSay(n: Int, total: Int) = "開始錄第${n}段，一共${total}段。隨便說一句話。"
    override fun voiceEnrollDone(name: String) = "聲紋「$name」已錄入。"
    override fun voiceEnrollFailed(reason: String) = "聲紋錄入失敗：$reason。"

    override fun durationText(durationMs: Long): String {
        val totalMinutes = durationMs / 60_000
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        val seconds = (durationMs % 60_000) / 1_000

        return when {
            hours > 0 && minutes > 0 -> "${hours}小時${minutes}分鐘"
            hours > 0 -> "${hours}小時"
            totalMinutes > 0 && seconds > 0 -> "${totalMinutes}分鐘${seconds}秒"
            totalMinutes > 0 -> "${totalMinutes}分鐘"
            else -> "${seconds.coerceAtLeast(1)}秒"
        }
    }
}

internal object JapanesePhrases : Phrases {
    override val languageTag: String = "ja"

    override fun timerSet(duration: String) = "タイマーを${duration}にセットしました。"
    override fun timerDone(duration: String) = "${duration}のタイマーが終わりました。"
    override fun clockTime(time: String) = "今は${time}です。"
    override fun clockDate(date: String) = "今日は${date}입니다。"
    override fun openingApp(app: String) = "${app}を開いています。"
    override fun appNotFound(app: String) = "${app}というアプリが見つかりません。"
    override fun wakeAck() = "はい、何でしょうか？"
    override fun workingOnIt() = "はい、対応します。"
    override fun stillWorking() = "まだ作業中です。あともう少しです。"
    override fun tryingAnotherWay() = "うまくいかなかったので、別の方法を試します。"
    override fun confirmPhoneControl(request: String) =
        "スマホを操作して${request}してもいいですか？続けるには「はい」と言ってください。"
    override fun didYouMean(heard: String, candidates: String) =
        "「${heard}」と聞こえました。${candidates}のことですか？"
    override fun whichApp(heard: String) =
        "「${heard}」というアプリが見つかりません。どのアプリのことですか？"
    override fun cancelled() = "はい、キャンセルしました。"
    override fun unhandled() = "これはまだできません。"
    override fun failed(reason: String) = "申し訳ありません、$reason。"
    override fun nothingHeard() = "何も聞こえませんでした。"
    override fun voiceNotRecognised() = "この声はこの電話に登録された声と違うため、実行しません。"
    override fun noMicrophone(cause: String) = "マイクのエラー：$cause"
    override fun voiceNotPermitted() = "その声にはスマホを操作する権限がないため、実行しません。"
    override fun voiceEnrollAskName() = "この声紋の名前は何にしますか？名前を一つ言ってください。"
    override fun voiceEnrollSay(n: Int, total: Int) =
        "録音を開始します。${total}回の${n}回目です。何か話してください。"
    override fun voiceEnrollDone(name: String) = "声紋「${name}」を登録しました。"
    override fun voiceEnrollFailed(reason: String) = "声紋の登録に失敗しました：$reason。"

    override fun durationText(durationMs: Long): String {
        val totalMinutes = durationMs / 60_000
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        val seconds = (durationMs % 60_000) / 1_000

        return when {
            hours > 0 && minutes > 0 -> "${hours}時間${minutes}分"
            hours > 0 -> "${hours}時間"
            totalMinutes > 0 && seconds > 0 -> "${totalMinutes}分${seconds}秒"
            totalMinutes > 0 -> "${totalMinutes}分"
            else -> "${seconds.coerceAtLeast(1)}秒"
        }
    }
}

internal object KoreanPhrases : Phrases {
    override val languageTag: String = "ko"

    override fun timerSet(duration: String) = "타이머를 $duration(으)로 설정했습니다."
    override fun timerDone(duration: String) = "${duration} 타이머가 끝났습니다."
    override fun clockTime(time: String) = "지금은 ${time}입니다."
    override fun clockDate(date: String) = "오늘은 ${date}입니다."
    override fun openingApp(app: String) = "$app 앱을 열고 있습니다."
    override fun appNotFound(app: String) = "$app 앱을 찾을 수 없습니다."
    override fun wakeAck() = "네, 말씀하세요."
    override fun workingOnIt() = "네, 진행하겠습니다."
    override fun stillWorking() = "아직 진행 중입니다. 조금 더 걸립니다."
    override fun tryingAnotherWay() = "잘 안 돼서 다른 방법으로 시도합니다."
    override fun confirmPhoneControl(request: String) =
        "휴대전화를 조작해서${request}할까요? 계속하려면 \u201C네\u201D라고 말씀하세요."
    override fun didYouMean(heard: String, candidates: String) =
        "\u201C${heard}\u201D라고 들렸습니다. ${candidates}인가요?"
    override fun whichApp(heard: String) = "\u201C$heard\u201D 앱을 찾을 수 없습니다. 어떤 앱인가요?"
    override fun cancelled() = "네, 취소했습니다."
    override fun unhandled() = "아직 그건 못 합니다."
    override fun failed(reason: String) = "죄송합니다, $reason."
    override fun nothingHeard() = "아무 소리도 들리지 않았습니다."
    override fun voiceNotRecognised() = "이 휴대전화에 등록된 목소리와 달라서 실행하지 않겠습니다."
    override fun noMicrophone(cause: String) = "마이크 오류: $cause"
    override fun voiceNotPermitted() = "그 목소리는 휴대전화를 조작할 권한이 없어 실행하지 않겠습니다."
    override fun voiceEnrollAskName() = "이 음성 지문의 이름을 뭐라고 할까요? 이름을 하나 말씀하세요."
    override fun voiceEnrollSay(n: Int, total: Int) =
        "녹음을 시작합니다. 전체 ${total}회 중 ${n}회째입니다. 아무 말이나 하세요."
    override fun voiceEnrollDone(name: String) = "음성 지문 \u201C$name\u201D을(를) 등록했습니다."
    override fun voiceEnrollFailed(reason: String) = "음성 지문 등록 실패: $reason."

    override fun durationText(durationMs: Long): String {
        val totalMinutes = durationMs / 60_000
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        val seconds = (durationMs % 60_000) / 1_000

        return when {
            hours > 0 && minutes > 0 -> "${hours}시간${minutes}분"
            hours > 0 -> "${hours}시간"
            totalMinutes > 0 && seconds > 0 -> "${totalMinutes}분${seconds}초"
            totalMinutes > 0 -> "${totalMinutes}분"
            else -> "${seconds.coerceAtLeast(1)}초"
        }
    }
}
