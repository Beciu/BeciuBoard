/*
 * Copyright (C) 2013 The Android Open Source Project
 * modified
 * SPDX-License-Identifier: Apache-2.0 AND GPL-3.0-only
 */

package helium314.keyboard.latin;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import helium314.keyboard.keyboard.Keyboard;
import helium314.keyboard.latin.common.ComposedData;
import helium314.keyboard.latin.dictionary.Dictionary;
import helium314.keyboard.latin.dictionary.DictionaryStats;
import helium314.keyboard.latin.settings.SettingsValuesForSuggestion;
import helium314.keyboard.latin.suggestions.SuggestionResults;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Interface that facilitates interaction with different kinds of dictionaries. Provides APIs to
 * instantiate and select the correct dictionaries (based on language and settings), update entries
 * and fetch suggestions. Currently AndroidSpellCheckerService and LatinIME both use
 * DictionaryFacilitator as a client for interacting with dictionaries.
 */
public interface DictionaryFacilitator {

    String[] ALL_DICTIONARY_TYPES = new String[] {
            Dictionary.TYPE_MAIN,
            Dictionary.TYPE_CONTACTS,
            Dictionary.TYPE_APPS,
            Dictionary.TYPE_USER_HISTORY,
            Dictionary.TYPE_USER};

    String[] DYNAMIC_DICTIONARY_TYPES = new String[] {
            Dictionary.TYPE_CONTACTS,
            Dictionary.TYPE_APPS,
            Dictionary.TYPE_USER_HISTORY,
            Dictionary.TYPE_USER};

    /**
     * Returns whether this facilitator is exactly for this locale.
     *
     * @param locale the locale to test against
     */
    boolean isForLocale(final Locale locale);

    interface DictionaryInitializationListener {
        void onUpdateMainDictionaryAvailability(boolean isMainDictionaryAvailable);
    }

    /**
     * Called every time {@link LatinIME} starts on a new text field.
     * <p>
     * WARNING: The service methods that call start/finish are very spammy.
     */
    void onStartInput();

    /**
     * Called every time the {@link LatinIME} finishes with the current text field.
     * May be followed by {@link #onStartInput} again in another text field,
     * or it may be done for a while.
     * <p>
     * WARNING: The service methods that call start/finish are very spammy.
     */
    void onFinishInput();

    /** whether a dictionary is set */
    boolean isActive();

    /** the locale provided in resetDictionaries */
    @NonNull Locale getMainLocale();

    /** the most "trusted" locale, differs from getMainLocale only if multilingual typing is used */
    @NonNull Locale getCurrentLocale();

    boolean usesSameSettings(
            @NonNull final List<Locale> locales,
            final boolean contacts,
            final boolean apps,
            final boolean personalization
    );

    /** switches to newLocale, gets secondary locales from current settings, and sets secondary dictionaries */
    void resetDictionaries(
            final Context context,
            final Locale newLocale,
            final boolean useContactsDict,
            final boolean useAppsDict,
            final boolean usePersonalizedDicts,
            final boolean forceReloadMainDictionary,
            final String dictNamePrefix,
            @Nullable final DictionaryInitializationListener listener);

    /** removes the word from all editable dictionaries, and adds it to a blacklist in case it's in a read-only dictionary */
    void removeWord(String word);

    void closeDictionaries();

    /** main dictionaries are loaded asynchronously after resetDictionaries */
    boolean hasAtLeastOneInitializedMainDictionary();

    /** main dictionaries are loaded asynchronously after resetDictionaries */
    boolean hasAtLeastOneUninitializedMainDictionary();

    /** main dictionaries are loaded asynchronously after resetDictionaries */
    void waitForLoadingMainDictionaries(final long timeout, final TimeUnit unit)
            throws InterruptedException;

    /** adds the word to user history dictionary, calls adjustConfindences, and might add it to personal dictionary if the setting is enabled */
    void addToUserHistory(final String suggestion, final boolean wasAutoCapitalized,
            @NonNull final NgramContext ngramContext, final long timeStampInSeconds,
            final boolean blockPotentiallyOffensive);

    /** adjust confidences for multilingual typing */
    void adjustConfidences(final String word, final boolean wasAutoCapitalized);

    /** a string with all used locales and their current confidences, null if multilingual typing is not used */
    @Nullable String localesAndConfidences();

    /** Tasta: with several languages, the one clearly being typed right now (null if unclear or only one) */
    @Nullable default java.util.Locale getPreferredLocale() { return null; }

    /** Tasta: frequency in the language being typed right now, or [getMainDictFrequency] if it's not a word there */
    default int getFrequencyInTypedLanguage(final String word) { return getMainDictFrequency(word); }

    /** Tasta: word pair probability ([word] after [ngramContext]) in the language being typed, -1 if none */
    default int getNgramFrequencyInTypedLanguage(final NgramContext ngramContext, final String word) { return -1; }

    /** completely removes the word from user history (currently not if event is a backspace event) */
    void unlearnFromUserHistory(String word, @NonNull NgramContext ngramContext, long timeStampInSeconds, UnlearnEvent event);

    @NonNull SuggestionResults getSuggestionResults(ComposedData composedData,
            NgramContext ngramContext, @NonNull Keyboard keyboard,
            SettingsValuesForSuggestion settingsValuesForSuggestion, int sessionId,
            InputStyle inputStyle);

    boolean isValidSpellingWord(final String word);

    boolean isValidSuggestionWord(final String word);

    /** Tasta: unigram frequency (0-255) of the word in the main dictionary of the current language, -1 if unknown */
    default int getMainDictFrequency(final String word) { return -1; }

    /** Tasta: frequency of [word] (as typed, or capitalized) in each language's main dictionary that has it */
    @NonNull default java.util.Map<String, Integer> getFrequencyByLanguage(final String word) { return java.util.Collections.emptyMap(); }

    /** Tasta: like getFrequencyByLanguage, but only the word as written (no capitalized form: maine is not Maine) */
    @NonNull default java.util.Map<String, Integer> getExactFrequencyByLanguage(final String word) { return java.util.Collections.emptyMap(); }

    /** Tasta: the pair [prev] [word] in the main dictionary of [language] (-1 if it has none) */
    default int getNgramFrequencyInLanguage(final String language, final String prev, final String word) { return -1; }

    /** Tasta: the words stored as following [prev] in the main dictionary of [language] */
    default java.util.List<String> getPairTargetsInLanguage(final String language, final String prev) { return java.util.Collections.emptyList(); }

    /** Tasta: the locales of the dictionaries in use, the main one first */
    @NonNull default java.util.List<Locale> getLocales() { return java.util.Collections.singletonList(getMainLocale()); }

    /** Tasta: the keyboard corrected words it had already committed ([old] to [corrected], [before] is the context of the
     *  first one): the history learns what stands there now, if it was going to learn the old words */
    default void correctUserHistory(@NonNull java.util.List<String> old, @NonNull java.util.List<String> corrected,
            @NonNull NgramContext before, long timeStampInSeconds, boolean blockPotentiallyOffensive) { }

    /** Tasta: the user saved [word], has it as a contact or typed it at least three times. Never waits. */
    default boolean isOwnWord(@NonNull String word) { return false; }

    /** Tasta: words of the user (saved ones, contacts, typed ones) that no main dictionary has, with their probability by
     *  dictionary type; null if they can't be read now. Not for the UI thread. */
    @Nullable default java.util.Map<String, java.util.Map<String, Integer>> getPersonalWords() { return null; }

    /** Tasta: the languages of the dictionaries in use */
    default java.util.List<String> getLanguages() { return java.util.Collections.emptyList(); }

    void clearUserHistoryDictionary(final Context context);

    @NonNull List<DictionaryStats> getDictionaryStats(final Context context);

    enum UnlearnEvent { BACKSPACE, REJECTION, REVERT }

    /** Tasta: whether another enabled language is likelier than [language] to be the one being typed */
    default boolean isLessLikelyLanguage(@NonNull String language) {
        return false;
    }
}
