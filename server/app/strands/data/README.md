# Strands data files

## `words.txt.gz`

The Strands dictionary: 356,482 lower-case words of 4–15 letters, one per line, sorted, LF line endings, gzip level 9 (no timestamp).

- **Source**: dwyl/english-words `words_alpha.txt` (The Unlicense, public domain). This is the same source as the Wordle guess list (`android/app/src/main/assets/wordle/valid-guesses.txt`).
- **Filter**: alphabetic words of 4–15 letters, de-duplicated.
- **Not derived from the puzzle source.**

It is used server-side only, to build each puzzle's `valid_words` list. The app never ships a dictionary.

## `blocklist.txt`

Family-safe blocklist. Listed words are never accepted or counted; a generated board that lets one be traced is **not** rejected — blocklisted words are only excluded from `valid_words` (plan §5.4 check 5 was dropped in T1b). Add to it freely.