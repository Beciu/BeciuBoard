// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

/**
 * Tasta: words often written together that are always two or more (dece -> de ce, alot -> a lot). Only forms that are no word
 * in either language and have one right spelling, so the words around them don't matter. The decoder splits many others itself
 * (nustiu -> nu știu, aswell -> as well).
 */
object TastaTogether {
    private val WORDS = mapOf(
        "en" to mapOf(
            "alot" to "a lot", "abit" to "a bit", "alittle" to "a little", "noone" to "no one", "infact" to "in fact",
            "aswell" to "as well", "atleast" to "at least", "eachother" to "each other", "ofcourse" to "of course",
            "infront" to "in front", "inorder" to "in order", "thankyou" to "thank you", "goodluck" to "good luck",
            "highschool" to "high school", "everytime" to "every time", "eventhough" to "even though", "aslong" to "as long",
            "upto" to "up to", "inspite" to "in spite", "outof" to "out of"),
        "ro" to mapOf(
            "dece" to "de ce", "dinou" to "din nou", "deobicei" to "de obicei", "deabia" to "de-abia", "deaceea" to "de aceea",
            "dealungul" to "de-a lungul", "deasemenea" to "de asemenea", "catde" to "cât de", "defapt" to "de fapt",
            "deacord" to "de acord", "deatunci" to "de atunci", "deacum" to "de acum", "deacolo" to "de acolo",
            "deaici" to "de aici", "catmai" to "cât mai", "inplus" to "în plus", "inschimb" to "în schimb",
            "inprincipiu" to "în principiu", "infine" to "în fine", "inloc" to "în loc", "pecare" to "pe care",
            "pentruca" to "pentru că", "asaca" to "așa că", "lafel" to "la fel", "laloc" to "la loc", "nuvreau" to "nu vreau",
            "nuam" to "nu am", "sieu" to "și eu", "cefaci" to "ce faci", "cemai" to "ce mai"),
    )

    /** the words meant by [typed] in one of [languages], with its capital, or null */
    fun split(typed: String, languages: Collection<String>): String? {
        if (typed.length < 4 || typed.drop(1).any { it.isUpperCase() }) return null
        val key = TastaText.strip(typed.lowercase())
        val words = languages.firstNotNullOfOrNull { WORDS[it]?.get(key) } ?: return null
        return if (typed[0].isUpperCase()) words.replaceFirstChar { it.uppercaseChar() } else words
    }
}
