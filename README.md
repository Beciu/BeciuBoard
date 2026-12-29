# BeciuBoard

An open source QWERTY keyboard for Android, made for people who type a lot in Romanian. It starts from [HeliBoard](https://github.com/Helium314/HeliBoard) and adds the Gboard features it was missing.

## What it adds to HeliBoard

### Autocorrect leaves real words alone

If you type a word that is in the dictionary, the keyboard does not swap it for a different word. Type "e", press space, and it stays "e" instead of turning into "eu". A single letter is never changed into another word.

The keyboard still adds missing diacritics, such as "sa" → "să" or "si" → "și", but only when the sentence makes it clear that this is what you meant.

The setting is called *Keep real words as typed*, under Settings → Text correction.

### Romanian and English in the same message

The Romanian keyboard also knows English, like Gboard with both languages selected. You can switch language in the middle of a sentence ("am un meeting la 3, vorbim după") without changing keyboards: words from both languages are suggested and corrected. English replacements such as "im" → "I'm" apply only while you are typing English, so a Romanian "il" becomes "îl", not "I'll". You can change this under Settings → Languages & Layouts → Română → Languages with dictionaries.

You don't need to type diacritics. The keyboard adds them when it is sure ("sa vin si eu maine" → "să vin și eu mâine") and leaves the word as you typed it when it isn't. Hyphens work the same way: "nam" becomes "n-am", "tiam" becomes "ți-am", and the word before decides between look-alikes ("ce sa intamplat" → "ce s-a întâmplat", "vreau sa" → "vreau să"). A hyphen you type is never removed. It doesn't add capitals you didn't type either: "you" doesn't become "You", and "cnd" doesn't become "CND".

### A new Romanian dictionary

The dictionary has the same words as HeliBoard's, but the frequencies come from Romanian subtitles (OpenSubtitles), so the words people use in everyday speech rank higher in suggestions. It also has word pairs, which help the keyboard guess the next word. Hyphenated forms ("într-o", "s-a", "n-am") are included, and the old cedilla letters ş and ţ were replaced with the correct comma-below ș and ț.

The English dictionary keeps HeliBoard's words and frequencies, but its word pairs now come from English subtitles too: up to 15 likely next words for each word instead of about 3.

After two words, the keyboard also looks at both of them, not only the last one: "ce mai" suggests "faci", where "mai" alone would suggest "mult". These two-word guesses come from the same subtitles (about 170,000 word combinations per language) and are stored in a separate file that is read from storage without loading it into memory.

While you type a word, the suggestion bar offers ways to finish it, ranked by how often each one follows the previous word in the subtitles: after "am uitat la" and "b", "birou" comes before words that are merely common. In a test with Romanian and English mixed, the word being typed (4 letters or longer) was offered after 1, 2 and 3 letters 27%, 38% and 63% of the time (18%, 29% and 54% before). Words that follow are taken from the language the previous word belongs to, so "am dormit do" offers "doar", not "don't". When the letters typed so far are already a word, its look-alikes keep their place, so typo fixes stay in view.

Romanian words that exist with a final "a" and a final "ă" (fața = the face, față = a face) are typed the same way without diacritics. The keyboard picks the form from the word before (o clipă, această echipă) and fixes it once the next word shows the other form was meant (mașina mea). The numbers come from the same subtitles.

A slip can also make another real word: "I can't fond my keys", "I have bene reading", "Am fist la mare". Once the next word is typed, the keyboard checks whether the words on both sides fit a word one letter away much better ("find", "been", "fost"). It changes the word only when the evidence is strong. Names (a capital in the middle of a sentence) are never changed. Neither are pairs that only differ in grammar, such as "am / a", "se / de" or "listens / listen". The counts of words and word pairs (seen at least 20 times in the subtitles) are stored in another file read straight from storage. Typos that are 2 letters off ("hsould", "osrrry") are also fixed when only one common word is that close, in either language, even in the middle of a sentence in the other one. A typo inside a hyphenated word is fixed part by part ("gpod-looking" → "good-looking", "reveiw-ul" → "review-ul").

### Words you keep undoing stop being corrected

When the keyboard corrects a word, you can undo it: press backspace right after, or tap your word (shown with ↶) in the suggestion bar. From then on, that word is left as you typed it until the keyboard restarts. After 3 undos it is kept for good. For example, if "tik" keeps turning into "țin", undo it three times and "tik" stays "tik". "țin" is still suggested for other words.

Words you never want suggested can be excluded: touch and hold one in the suggestion bar, then the bin. You can still type an excluded word yourself.

Both lists are under Settings → Text correction → Kept and excluded words. There you can:

- see which words are kept, and what they were corrected to;
- let autocorrect change a kept word again;
- exclude a word by hand, or allow an excluded word again;
- choose how many undos it takes to keep a word.

### Verification codes from text messages

When a verification code arrives by SMS ("Codul tău de verificare este 739201", "G-482913 is your Google verification code"), it shows up in the suggestion bar, and one tap types it, as in Gboard. It shows up at once if the keyboard is already open. A code is offered for 10 minutes, until you use it or close it with ✕.

Gboard gets these codes from Google Messages and Google Play services. An open source keyboard has to read the SMS inbox itself, so BeciuBoard asks for the SMS permission once, when you open its settings. It reads only the messages of the last 10 minutes, only when the keyboard opens or a new message arrives. Nothing is stored or sent anywhere. You can turn this off under Settings → Text correction → Suggest codes from text messages.

Android 13 and newer may block the SMS permission for apps installed from an APK. If you are never asked, or the switch does not stay on, open App info for BeciuBoard, tap ⋮ → Allow restricted settings, then Permissions → SMS → Allow. Codes that come in RCS chats are not seen, because RCS messages are not stored in the SMS inbox. A code you copy (for example with "Copy code" in the message notification) is offered from the clipboard as before.

### GIFs and stickers sent straight into the app

The GIF button in the toolbar opens a panel with search, recent and trending GIFs, stickers and favourites. You type the search with the keyboard's own keys, as in Gboard.

When you tap a GIF, the keyboard sends it into the open app as an image, if the app accepts images from keyboards. If it doesn't, the keyboard either sends the GIF's link or copies it so you can paste it. You pick which one under Settings → GIFs and stickers. Discord, Element, TeamSpeak, Steam, Revolt and Guilded always get the link in that case, because they show links as GIFs.

Gboard still gets its GIFs from Tenor, but through access that Google gives only to its own apps. Tenor's public API closed on 30 June 2026, so this keyboard uses [KLIPY](https://klipy.com), which speaks the same protocol and was made as Tenor's replacement. You can also choose GIPHY, or Tenor if you have an older key that still works. You need a free API key:

1. Create an account at [partner.klipy.com](https://partner.klipy.com).
2. Add a platform and copy its API key.
3. Open Settings → GIFs and stickers → KLIPY API key and paste the key.

The GIF panel is the only part of the keyboard that uses the internet. Without a key, it shows only your recent GIFs and favourites.

### Updates itself

BeciuBoard checks its GitHub releases about every 6 hours, only on Wi-Fi. A new version is installed only while the keyboard is closed, and only if it is signed with the same key as the installed app. The first time, Android asks you once to allow BeciuBoard to install apps (tap the notification, then turn on "Allow from this source"). After that, updates install without asking (Android 12 and newer). You can turn this off, or check now, under Settings → About. The request to GitHub carries no personal data.

### Open source glide typing

You can type by sliding your finger across the letters without the closed Google library that HeliBoard needs for this. The decoder was written from scratch. It works in all the languages your keyboard has on, also mixed in one sentence, as long as the language has a dictionary. It also knows words you saved, and words you typed at least three times. Turn it on under Settings → Gesture Typing.

## Install

1. Download the APK from [Releases](../../releases/latest).
2. Open it on your phone and allow installs from that source if the phone asks.
3. Open the BeciuBoard app and follow the steps: enable the keyboard, then pick it as your default keyboard.

Everything else comes from HeliBoard: clipboard history, emoji search, one-handed mode, floating keyboard, number row, themes and more.

### With Obtainium

[Obtainium](https://github.com/ImranR98/Obtainium) installs apps from their GitHub releases and tells you when there is a new version. With Obtainium installed, open one of these links on your phone:

- [Add BeciuBoard](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fapp%2F%257B%2522id%2522%253A%2522ro.tasta.keyboard%2522%252C%2522url%2522%253A%2522https%253A%252F%252Fgithub.com%252FBeciu%252FBeciuBoard%2522%252C%2522author%2522%253A%2522Beciu%2522%252C%2522name%2522%253A%2522BeciuBoard%2522%252C%2522additionalSettings%2522%253A%2522%257B%255C%2522apkFilterRegEx%255C%2522%253A%255C%2522BeciuBoard-%255B0-9.%255D%252B%255C%255C%255C%255C.apk%2524%255C%2522%257D%2522%257D): the normal version, for most people
- [Add BeciuBoard with SMS codes](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fapp%2F%257B%2522id%2522%253A%2522ro.tasta.keyboard%2522%252C%2522url%2522%253A%2522https%253A%252F%252Fgithub.com%252FBeciu%252FBeciuBoard%2522%252C%2522author%2522%253A%2522Beciu%2522%252C%2522name%2522%253A%2522BeciuBoard%2522%252C%2522additionalSettings%2522%253A%2522%257B%255C%2522apkFilterRegEx%255C%2522%253A%255C%2522-sms%255C%255C%255C%255C.apk%2524%255C%2522%257D%2522%257D): the `-sms` version

You can also tap Add App in Obtainium and paste `https://github.com/Beciu/BeciuBoard`. Every release has two APKs, so set "Filter links by regex" to `BeciuBoard-[0-9.]+\.apk$` for the normal version or `-sms\.apk$` for the SMS one.

If you use Obtainium, leave BeciuBoard's own automatic updates off, so that only one of them updates the app.

## What was tested

All tests ran on an Android 16 emulator. Nothing has been tested on a real phone yet.

- Autocorrect: "e" stays "e"; "tik" corrected to "ții" shows ↶ tik, one tap brings "tik" back and keeps it, and the word appears under Kept and excluded words.
- Romanian and English together: "sa vin si eu maine la meeting, im sure it will be fine" becomes "Să vin și eu mâine la meeting, I'm sure it will be fine".

Autocorrect was also measured with a typing test (see [COMPARISON.md](COMPARISON.md#how-autocorrect-was-measured)). The keyboard had Romanian and English on and messages were typed without diacritics. 1.0.2 is the previous version. The newest rules were shaped by looking at the mistakes in these sentences, so the table can be a bit optimistic. On 400 new sentences nobody had looked at (200 Romanian, 200 English, with typos, keys at Gboard's size) the current version got 95.5% and 97.0% of words right, and changed 7 of 861 and 3 of 1230 correct words by mistake. The next word was among the three suggestions shown before typing 27.2% of the time in Romanian and 25.3% in English (about 24% in both with word pairs only; 16% in English before the English word pairs were added).

| Messages | Measure | 1.0.2 | Now |
|---|---|---|---|
| Romanian and English mixed, with typos | words right | 87.3% | 96.0% |
| | typos fixed | 60% | 87% |
| Romanian and English mixed, typed perfectly | correct words changed by mistake | 63 of 1458 | 9 of 1458 |
| Romanian only, with typos | words right | 91.3% | 95.4% |
| English only, with typos | words right | 89.0% | 97.2% |
| | correct words changed by mistake | 83 of 1203 | 4 of 1203 |
| Romanian with "s-a", "n-am", "ți-am" typed without hyphens, typed perfectly | hyphenated words right | 27 of 95 | 91 of 95 |
| | words right | 83.9% | 98.1% |
| The same, with typos | hyphenated words right | 21 of 94 | 86 of 95 |

Head to head with Gboard 15.1 on the same emulator: both keyboards had Romanian and English on and got exactly the same screen taps, with typos and no diacritics (100 English, 100 Romanian and 204 mixed sentences). Words right: English 98.2% (Gboard 97.6%), Romanian 94.1% (Gboard 87.4%), mixed 96.6% (Gboard 91.3%). BeciuBoard also fixed more typos and changed fewer correct words in all three.

- Verification codes: a text message sent to the emulator showed its code in the suggestion bar at once, and one tap typed it; a code that arrived while the keyboard was closed showed when it opened.
- GIFs in Element and Element X: the GIF arrived in the chat as an animated image (`image/gif`) on a local Matrix server. Element shows a preview first; Element X sends it right away.
- GIFs in other fields: link sent into a text-only field, search, stickers.
- Glide typing: 38 of 40 Romanian words recognised correctly.

The GIF tests used a local test server instead of KLIPY. WhatsApp, Instagram, Discord and TeamSpeak were not tested because they need accounts. How they behave depends on what each app accepts.

## Build

You need the Android SDK and NDK. It builds like any Gradle project:

```sh
./gradlew assembleRelease
```

`tools/build-in-docker.sh` builds it inside a Docker container that already has the SDK.

## License and credits

The code is GPL-3.0, like HeliBoard. See [LICENSE](LICENSE).

The keyboard is based on [HeliBoard](https://github.com/Helium314/HeliBoard), which is based on [OpenBoard](https://github.com/openboard-team/openboard) and the AOSP keyboard. The AOSP code is Apache 2.0 ([LICENSE-Apache-2.0](LICENSE-Apache-2.0)). The BeciuBoard icon (two Bs, one on top of the other, that make one big B, on a normal key layout; its key letters are from Roboto, Apache 2.0) was made for this project and is GPL-3.0 like the code. Some HeliBoard images are CC BY-SA 4.0 ([LICENSE-CC-BY-SA-4.0](LICENSE-CC-BY-SA-4.0)). The Romanian word frequencies come from the OpenSubtitles corpus. The emoji dictionaries (emoji_ro, emoji_en) come from [HeliBoard's dictionary repository](https://codeberg.org/Helium314/aosp-dictionaries) and are built from Unicode CLDR data (Unicode License v3) and Signal's emoji search data (AGPL-3.0).
