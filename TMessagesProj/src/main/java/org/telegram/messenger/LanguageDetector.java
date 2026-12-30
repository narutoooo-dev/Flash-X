package org.telegram.messenger;

public class LanguageDetector {
    public interface StringCallback {
        void run(String str);
    }
    public interface ExceptionCallback {
        void run(Exception e);
    }

    public static boolean hasSupport() {
        return true;
    }

    public static void detectLanguage(String text, StringCallback onSuccess, ExceptionCallback onFail) {
        detectLanguage(text, onSuccess, onFail, false);
    }

    public static void detectLanguage(String text, StringCallback onSuccess, ExceptionCallback onFail, boolean initializeFirst) {
        try {
            if (initializeFirst) {
                com.google.mlkit.common.sdkinternal.MlKitContext.zza(ApplicationLoader.applicationContext);
            }
            com.google.mlkit.nl.languageid.LanguageIdentification.getClient()
                .identifyLanguage(text)
                .addOnSuccessListener(str -> {
                    if (onSuccess != null) {
                        onSuccess.run(correctDetectedLanguage(text, str));
                    }
                })
                .addOnFailureListener(e -> {
                    if (onFail != null) {
                        onFail.run(e);
                    }
                });
        } catch (IllegalStateException e) {
            if (!initializeFirst) {
                detectLanguage(text, onSuccess, onFail, true);
            } else {
                if (onFail != null) {
                    onFail.run(e);
                }
                FileLog.e(e, false);
            }
        } catch (Exception e) {
            if (onFail != null) {
                onFail.run(e);
            }
            FileLog.e(e);
        } catch (Throwable t) {
            if (onFail != null) {
                onFail.run(null);
            }
            FileLog.e(t, false);
        }
    }

    // ML Kit's identifyLanguage returns a single best guess with no
    // confidence, and on short Arabic-script chat messages it regularly
    // guesses Sindhi/Urdu/Persian for plain Arabic (Egyptian dialect
    // especially). That wrong code was then persisted per message and
    // shown in the chat translation bar ("Show Original (Sindhi)" over
    // an Arabic chat) and, being absent from the user's do-not-translate
    // list, also made the bar appear at all. The Arabic-script languages
    // are told apart by letters only some of them use, so re-check the
    // guess against the letters actually present: script alone is not
    // enough, and a language whose distinctive letters are absent while
    // Arabic's own letters/words are present is not that language.
    // Also used to re-validate language codes stored by older builds.
    public static String correctDetectedLanguage(String text, String detected) {
        if (text == null || text.isEmpty()) {
            return detected;
        }
        int arabicScript = 0, latin = 0;
        int sindhi = 0, urdu = 0, pashto = 0, kurdish = 0, uyghur = 0;
        int persianShared = 0, arabicLetters = 0;
        for (int i = 0; i < text.length(); ++i) {
            char c = text.charAt(i);
            if (!Character.isLetter(c)) {
                continue;
            }
            if ((c >= 0x0600 && c <= 0x06FF) || (c >= 0x0750 && c <= 0x077F)
                    || (c >= 0x08A0 && c <= 0x08FF) || (c >= 0xFB50 && c <= 0xFDFF)
                    || (c >= 0xFE70 && c <= 0xFEFF)) {
                ++arabicScript;
                switch (c) {
                    // Sindhi-only letters (implosives and friends)
                    case 0x067B: case 0x067A: case 0x0680: case 0x0683:
                    case 0x0684: case 0x0687: case 0x068C: case 0x068D:
                    case 0x0699: case 0x06A6: case 0x06AA: case 0x06B1:
                    case 0x06B3:
                        ++sindhi;
                        break;
                    // Urdu-only letters
                    case 0x0679: case 0x0688: case 0x0691: case 0x06BA:
                    case 0x06BE: case 0x06C1: case 0x06D2: case 0x06D3:
                        ++urdu;
                        break;
                    // Pashto-only letters
                    case 0x067C: case 0x0681: case 0x0685: case 0x0689:
                    case 0x0693: case 0x0696: case 0x069A: case 0x06AB:
                    case 0x06BC: case 0x06CD:
                        ++pashto;
                        break;
                    // Sorani Kurdish-only letters
                    case 0x0695: case 0x06B5: case 0x06C6: case 0x06CE:
                    case 0x06D5:
                        ++kurdish;
                        break;
                    // Uyghur-only letters
                    case 0x06C7: case 0x06C8: case 0x06CB:
                        ++uyghur;
                        break;
                    // Letters Persian/Urdu/Pashto/Sindhi use but Arabic
                    // does not (گ چ پ ژ, Farsi yeh ی, keheh ک)
                    case 0x067E: case 0x0686: case 0x0698: case 0x06A9:
                    case 0x06AF: case 0x06CC:
                        ++persianShared;
                        break;
                    // Letters Arabic uses but Persian/Urdu do not
                    // (ة ى ي ك ؤ ئ)
                    case 0x0624: case 0x0626: case 0x0629: case 0x0643:
                    case 0x0649: case 0x064A:
                        ++arabicLetters;
                        break;
                }
            } else if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= 0x00C0 && c <= 0x024F)) {
                ++latin;
            }
        }
        boolean detectedArabicScript = "ar".equals(detected) || "fa".equals(detected)
            || "ur".equals(detected) || "ps".equals(detected) || "sd".equals(detected)
            || "ku".equals(detected) || "ug".equals(detected);
        if (arabicScript == 0) {
            // No Arabic-script letters at all: an Arabic-script guess
            // cannot be right; unknown is more honest than a wrong label.
            return detectedArabicScript ? "und" : detected;
        }
        if (latin > arabicScript) {
            // Mostly Latin text with a stray Arabic-script word: the
            // message is not in an Arabic-script language.
            if (!detectedArabicScript) {
                return detected;
            }
            return containsEnglishWord(text) ? "en" : "und";
        }
        // Arabic script dominates: decide by distinctive letters.
        if (sindhi > 0 && sindhi >= urdu) {
            return "sd";
        }
        if (pashto > 0 && arabicLetters == 0) {
            return "ps";
        }
        if (urdu > 0) {
            // Sindhi shares some Urdu letters; without Sindhi-only
            // letters an ML Kit Sindhi guess is kept only if it made
            // one, otherwise this is Urdu.
            return "sd".equals(detected) && sindhi > 0 ? "sd" : "ur";
        }
        if (kurdish > 0 && arabicLetters == 0) {
            return "ku";
        }
        if (uyghur > 0 && arabicLetters == 0) {
            return "ug";
        }
        if (arabicLetters > 0) {
            // ة/ى/ي/ك/ؤ/ئ present: Arabic, whatever ML Kit guessed,
            // unless the text also carries many Persian/Urdu letters
            // and no Arabic words (mixed quotes, names).
            if (persianShared > arabicLetters * 2 && !containsArabicWord(text)) {
                return "fa".equals(detected) || "ur".equals(detected) ? detected : "fa";
            }
            return "ar";
        }
        if (persianShared > 0) {
            // گ/چ/پ/ژ/ی/ک with no Arabic-only letters: Persian or Urdu
            // (or Sindhi/Pashto, handled above by their own letters).
            if ("fa".equals(detected) || "ur".equals(detected)
                    || "ps".equals(detected) || "sd".equals(detected)) {
                return detected;
            }
            return containsArabicWord(text) ? "ar" : "fa";
        }
        // Only letters every Arabic-script language shares (e.g.
        // "سلام", "مرحبا", "تمام"). Keep a Persian guess only when
        // Persian words back it up; otherwise this is Arabic, not the
        // Sindhi/Urdu ML Kit likes to guess for short chat messages.
        if ("fa".equals(detected) && containsPersianWord(text)) {
            return "fa";
        }
        if (containsArabicWord(text) || !"fa".equals(detected)) {
            return "ar";
        }
        return detected;
    }

    private static boolean containsWord(String text, String[] words) {
        // Word-boundary check on letters only, so punctuation, emoji and
        // attached prefixes do not hide a word and substrings of longer
        // words do not count.
        int length = text.length();
        for (String word : words) {
            int from = 0;
            while (from <= length - word.length()) {
                int at = text.indexOf(word, from);
                if (at < 0) {
                    break;
                }
                boolean beforeOk = at == 0 || !Character.isLetter(text.charAt(at - 1));
                int after = at + word.length();
                boolean afterOk = after >= length || !Character.isLetter(text.charAt(after));
                if (beforeOk && afterOk) {
                    return true;
                }
                from = at + 1;
            }
        }
        return false;
    }

    private static boolean containsArabicWord(String text) {
        return containsWord(text, new String[] {
            // Fusha
            "في", "من", "إلى", "على", "أن", "إن", "ما", "لا", "لم", "لن",
            "هو", "هي", "هذا", "هذه", "ذلك", "كيف", "متى", "أين", "لماذا",
            "عند", "بعد", "قبل", "بين", "غير", "أيضا", "جدا", "الآن",
            "اليوم", "غدا", "شكرا", "مرحبا", "أهلا", "سلام", "تمام",
            "نعم", "حسنا", "طيب", "ممكن", "أريد", "عندي", "معك", "معي",
            // Egyptian dialect, the chat language ML Kit misreads most
            "ازيك", "إزيك", "عامل", "ايه", "إيه", "كده", "عشان", "علشان",
            "مش", "يلا", "دلوقتي", "النهارده", "بكره", "اوي", "أوي",
            "خالص", "لسه", "كمان", "عايز", "عاوز", "هروح", "جاي", "رايح",
            "فين", "امتى", "ازاي", "ليه", "مين", "حاجه", "حاجة", "كله",
            "بس", "يعني", "اصلا", "أصلا", "برضه", "كدا", "ده", "دي",
            "دول", "احنا", "إحنا", "انت", "أنت", "انتي", "هو", "هي",
            "معلش", "ربنا", "انشاء", "إن شاء"
        });
    }

    private static boolean containsPersianWord(String text) {
        return containsWord(text, new String[] {
            "تو", "او", "شما", "است", "هست", "نیست", "بود",
            "را", "که", "این", "آن", "با", "برای", "از", "در", "به",
            "می", "نمی", "هم", "اگر", "اما", "چون", "تا", "بر", "بی",
            "دوست", "کتاب", "خوب", "بد", "بزرگ", "کوچک"
        });
    }

    private static boolean containsEnglishWord(String text) {
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        return containsWord(lower, new String[] {
            "the", "and", "you", "are", "is", "to", "of", "in", "for",
            "with", "that", "this", "have", "not", "but", "what", "when",
            "how", "all", "can", "will", "just", "ok", "okay", "yes",
            "no", "hi", "hello", "thanks", "thank", "please", "good",
            "morning", "night", "today", "tomorrow", "now", "then",
            "bro", "man", "game", "play", "send", "sent", "see", "look"
        });
    }
}
