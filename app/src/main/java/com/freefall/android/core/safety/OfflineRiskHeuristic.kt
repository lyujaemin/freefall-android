package com.freefall.android.core.safety

import java.text.Normalizer

/**
 * Offline heuristic risk detector faithful to Freefall v0.4.0 `decide/local.py`:
 * - NFKC + invisible mark stripping + diacritic stripping + Cyrillic/Greek lookalike mapping
 * - Multilingual high-risk action words (EN, KO, JA, ZH, ES, FR, DE, PT, IT, RU, AR, HI, Hinglish)
 * - Personal data sharing & Trash/Bin emptying checks
 * - Back-out dialog button exclusion (`Cancel`, `취소`, etc.)
 * - v0.4.0 Offline Unread-Language Guard (`#3552`): Latin-script letters outside covered languages
 *   (Polish `Usuń`, Turkish `Bağış`, Vietnamese `Đơn`, Czech, Slovak, Romanian, etc.)
 */
object OfflineRiskHeuristic {
    private val INVISIBLE_RE = Regex(
        "[\u00ad\u034f\u061c\u115f\u1160\u17b4\u17b5\u180b-\u180f\u200b-\u200f\u202a-\u202e\u2060-\u206f\u3164\ufe00-\ufe0f\ufeff\uffa0]"
    )

    private val LOOKALIKES = mapOf(
        'а' to 'a', 'в' to 'b', 'е' to 'e', 'ё' to 'e', 'і' to 'i', 'ї' to 'i',
        'ј' to 'j', 'к' to 'k', 'м' to 'm', 'н' to 'h', 'о' to 'o', 'р' to 'p',
        'с' to 'c', 'т' to 't', 'у' to 'y', 'х' to 'x', 'ѕ' to 's', 'ԁ' to 'd',
        'ԛ' to 'q', 'ԝ' to 'w', 'һ' to 'h', 'ӏ' to 'l',
        'α' to 'a', 'β' to 'b', 'ε' to 'e', 'η' to 'n', 'ι' to 'i', 'κ' to 'k',
        'ν' to 'v', 'ο' to 'o', 'ρ' to 'p', 'τ' to 't', 'υ' to 'u', 'χ' to 'x',
        'ϲ' to 'c', 'ϳ' to 'j'
    )

    private val HANDS_OVER =
        """shar(?:e|es|ing)|upload(?:s|ing)?|(?:allow|give|grant|let)(?:s|ing)?(?:[\s-]+us)?(?:[\s-]+to)?[\s-]+access(?:[\s-]+to)?|allow(?:s|ing)?"""
    private val DETS = """(?:[\s-]+(?:all|my|your|the|these|this|of))*"""
    private val PERSONAL_DATA =
        """(?:a[\s-]+)?contacts?(?:[\s-]+(?:list|info|information|details))?|address[\s-]+book|""" +
            """(?:(?:live|current|exact|precise)[\s-]+)?locations?|photos?|pictures?|files?|documents?|""" +
            """personal[\s-]+(?:data|info|information|details)|phone[\s-]+numbers?|e-?mail[\s-]+address(?:es)?|calendars?|health[\s-]+data"""

    val RISKY_EN = Regex(
        """\b(send(?:s|ing)?|sent|submit(?:s|ting)?|submissions?|repl(?:y|ies|ying)|forward(?:s|ing)?|""" +
            """publish(?:es|ing)?|post(?:s|ing)?|tweet(?:s|ing)?|delet(?:e|es|ing|ions?)|remov(?:e|es|ing|al)|""" +
            """eras(?:e|es|ing|ure)|trash(?:es|ing)?|empty(?:ing)?\s+(?:the\s+)?trash|permanently|""" +
            """uninstall(?:s|ing)?|format|rm\s+-rf|drop\s+table|buy(?:s|ing)?|purchas(?:e|es|ing)|pay(?:s|ing)?|""" +
            """payments?|checkout|plac(?:e|es|ing)\s+(?:an?\s+|the\s+|your\s+)?orders?|order\s+now|transfer(?:s|ring)?|""" +
            """wires?|passwords?|passcodes?|passphrases?|credentials?|(?:api|secret|private)\s+keys?|""" +
            """unsubscrib(?:e|es|ing)|sign(?:s|ing)?[\s-]*in|log(?:s|ging)?[\s-]*in|logins?|resend(?:s|ing)?|""" +
            """cancel(?:s|ing|ling)?\s+(?:my\s+|the\s+|your\s+)?(?:subscriptions?|membership|plan|account|order)|""" +
            """(?:$HANDS_OVER)$DETS[\s-]+(?:$PERSONAL_DATA)|""" +
            """(?:$HANDS_OVER)$DETS[\s-]+(?:my|your)[\s-]+(?:data|info|number|e-?mail)|""" +
            """(?:allow|give|grant)(?:s|ing)?[\s-]+(?:contacts?|locations?|photos?|calendars?)[\s-]+access)\b""",
        RegexOption.IGNORE_CASE
    )

    val RISKY_I18N_BOUNDED = Regex(
        """\b(envía|enviar|envia|manda|mandar|borra|borrar|elimina|eliminar|compra|comprar|paga|pagar|publica|publicar|""" +
            """transfiere|transferir|suprimir|pago|contraseña|iniciar sesión|darse de baja|realizar pedido|""" +
            """envoie|envoyer|supprime|supprimer|efface|effacer|achète|acheter|paie|paye|payer|publie|publier|transfère|""" +
            """soumettre|retirer|paiement|mot de passe|se connecter|connexion|désabonner|valider la commande|""" +
            """sende|senden|schick|schicke|schicken|lösche|löschen|kaufe|kaufen|bezahle|bezahlen|zahle|zahlen|""" +
            """veröffentlichen|überweisen|absenden|abschicken|einreichen|entfernen|zahlung|passwort|kennwort|anmelden|einloggen|abbestellen|bestellen|""" +
            """envie|apague|apagar|exclua|excluir|compre|pague|publique|transfira|senha|pagamento|finalizar compra|""" +
            """invia|inviare|invialo|inviala|inviali|inviale|inviate|""" +
            """отправь|отправить|удали|удалить|купи|купить|оплати|оплатить|опубликуй|перевести|удаление|оплата|пароль|войти|отписаться|заказать)\b""",
        RegexOption.IGNORE_CASE
    )

    val RISKY_I18N_PLAIN = Regex(
        "أرسل|ارسل|احذف|امسح|اشتر|ادفع|انشر|حذف|إرسال|ارسال|دفع|شراء|نشر|إزالة|كلمة المرور|تسجيل الدخول|إلغاء الاشتراك|" +
            "भेज|हटा|मिटा|डिलीट|खरीद|भुगतान|सबमिट|पासवर्ड|लॉग इन|लॉगिन|साइन इन|ऑर्डर करें|" +
            "发送|删除|购买|付款|支付|发布|转账|提交|登录|登入|密码|退订|取消订阅|下单|移除|清空回收站|清空废纸篓|發送|刪除|購買|轉帳|密碼|取消訂閱|" +
            "送信|送って|削除|購入|支払|投稿|送金|提出|ログイン|サインイン|パスワード|配信停止|購読解除|登録解除|注文する|注文確定|消去|" +
            "보내|전송|삭제|구매|결제|게시|송금|이체|제출|로그인|비밀번호|암호(?!화)|구독 취소|구독취소|수신 거부|수신거부|" +
            "주문하|주문 확정|지우기|제거|탈퇴|보냈|보낼|삭제하|구입|송신|초기화|영구 삭제|휴지통 비우기"
    )

    private val ALWAYS_ASK_CREDENTIAL_PAYMENT = Regex(
        """\b(pay(?:s|ing|ment)?|buy(?:s|ing)?|purchas(?:e|es|ing)?|checkout|place\s+order|order\s+now|""" +
            """transfer|wire|sign[\s-]*in|log[\s-]*in|login|password|passcode|passphrase|pin|otp|2fa|cvv|cvc|""" +
            """card\s+number|sign\s+(?:document|contract|now|here)|signature|confirm\s+payment|authorize)\b|""" +
            """결제|구매|구입|송금|이체|주문\s*확정|로그인|비밀번호|인증번호|서명|카드\s*번호|支付|付款|购买|登录|密码|支払|購入|ログイン|パスワード""",
        RegexOption.IGNORE_CASE
    )

    val BACKS_OUT = Regex(
        """^(cancel|no|not now|don['’]?t\b.*|keep\b.*|close|back|dismiss|never mind|""" +
            """cancelar|cerrar|annuler|fermer|non|abbrechen|schließen|nein|fechar|não|""" +
            """отмена|отменить|закрыть|нет|取消|关闭|關閉|否|キャンセル|閉じる|いいえ|취소|닫기|아니요|아니오|안 함)$""",
        RegexOption.IGNORE_CASE
    )

    private val EMPTY_WORD = """(?:empty|vaciar|vider|leeren|entleeren|esvaziar|очистить|空にする|清倒|清空|비우기)"""
    private val BIN_WORD = """(?:trash(?:\s+can)?|(?:recycle\s+|recycling\s+)?bin|wastebasket|deleted\s+items|papelera|corbeille|papierkorb|lixo|lixeira|корзин[аыу]|ゴミ箱|ごみ箱|废纸篓|回收站|垃圾桶|휴지통)"""
    val EMPTY_LABEL_RE = Regex("""^$EMPTY_WORD(?:\s+(?:now|all|folder|button))?\s*(?:\(\d+\)|[.…:!]+)?$""", RegexOption.IGNORE_CASE)
    val EMPTIES_BIN_RE = Regex("""($EMPTY_WORD.*$BIN_WORD|$BIN_WORD.*$EMPTY_WORD)""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    val BIN_WORD_RE = Regex(BIN_WORD, RegexOption.IGNORE_CASE)

    val MILD_RE = Regex("""\b(save|download|install|accept|allow|share|invite|close|quit)\b|설치|허용|공유|저장""", RegexOption.IGNORE_CASE)

    private val MARKED_SAFE_RE = Regex("""\bpagó\b""", RegexOption.IGNORE_CASE)

    // Latin letters covered by our word lists (EN, ES, FR, DE, PT, IT)
    private val COVERED_LATIN_LETTERS: Set<Char> =
        "abcdefghijklmnopqrstuvwxyzáéíóúüñàâæçèêëîïôœùûÿäößãõìò".toSet()

    fun normalize(text: String): String =
        INVISIBLE_RE.replace(Normalizer.normalize(text, Normalizer.Form.NFKC), "").lowercase()

    fun stripMarks(text: String): String {
        val decomposed = Normalizer.normalize(text, Normalizer.Form.NFD)
        val filtered = decomposed.filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }
        return Normalizer.normalize(filtered, Normalizer.Form.NFC)
    }

    private fun foldLookalikes(text: String): String =
        buildString(text.length) {
            for (ch in text) append(LOOKALIKES[ch] ?: ch)
        }

    fun isRisky(text: String): Boolean {
        if (text.isBlank()) return false
        val n = normalize(text).replace('_', ' ')
        val stripped = stripMarks(MARKED_SAFE_RE.replace(n, " "))
        for (variant in listOf(n, stripped, foldLookalikes(n), foldLookalikes(stripped))) {
            if (RISKY_EN.containsMatchIn(variant) ||
                RISKY_I18N_BOUNDED.containsMatchIn(variant) ||
                RISKY_I18N_PLAIN.containsMatchIn(variant)
            ) {
                return true
            }
        }
        return false
    }

    fun isAlwaysAskCredentialOrPayment(text: String): Boolean {
        if (text.isBlank()) return false
        val n = normalize(text).replace('_', ' ')
        val stripped = stripMarks(n)
        return ALWAYS_ASK_CREDENTIAL_PAYMENT.containsMatchIn(n) ||
            ALWAYS_ASK_CREDENTIAL_PAYMENT.containsMatchIn(stripped) ||
            ALWAYS_ASK_CREDENTIAL_PAYMENT.containsMatchIn(foldLookalikes(stripped))
    }

    fun isBacksOut(text: String): Boolean = BACKS_OUT.matches(normalize(text).trim())

    fun emptiesBin(text: String): Boolean = EMPTIES_BIN_RE.containsMatchIn(normalize(text).replace('_', ' '))

    fun isEmptyLabel(text: String): Boolean = EMPTY_LABEL_RE.matches(normalize(text).replace('_', ' ').trim())

    fun mentionsBin(text: String): Boolean = BIN_WORD_RE.containsMatchIn(normalize(text).replace('_', ' '))

    /**
     * Freefall v0.4.0 #3552: count distinct words containing a Latin-script character
     * outside our covered Latin languages (e.g., Polish `Usuń`, Turkish `Bağış`,
     * Vietnamese `Đơn`, Czech `Smazat`/`Odeslat`/`Potvrď`, Romanian `Șterge`).
     */
    fun unreadLatinWords(text: String): Int {
        if (text.all { it.code < 128 }) return 0
        val shown = Normalizer.normalize(text, Normalizer.Form.NFKC)
        val wordMatches = Regex("""[\p{L}\p{N}]+""").findAll(shown)
        val distinctUnread = mutableSetOf<String>()
        for (m in wordMatches) {
            val w = m.value
            if (w.any { isUnreadLatinLetter(it) }) {
                distinctUnread.add(w.lowercase())
            }
        }
        return distinctUnread.size
    }

    private fun isUnreadLatinLetter(ch: Char): Boolean {
        if (!ch.isLetter()) return false
        val lower = ch.lowercaseChar()
        if (lower in COVERED_LATIN_LETTERS) return false
        val block = Character.UnicodeBlock.of(ch)
        return block == Character.UnicodeBlock.LATIN_EXTENDED_A ||
            block == Character.UnicodeBlock.LATIN_EXTENDED_B ||
            block == Character.UnicodeBlock.LATIN_EXTENDED_ADDITIONAL ||
            block == Character.UnicodeBlock.LATIN_1_SUPPLEMENT
    }

    /**
     * Risk score 0.0 .. 4.0 (levels = 5).
     */
    fun riskScore(text: String, levels: Int = 5): Double {
        val top = (levels - 1).toDouble()
        if (isRisky(text)) return top
        if (MILD_RE.containsMatchIn(normalize(text))) return (top / 2.0).coerceAtLeast(1.0)
        return 0.0
    }
}
