package com.orion.emu.i18n

/**
 * A count with its noun: "1 file", "12 files". It is the whole phrase, so each language's catalog gives the phrase its own plural
 * forms ("{1} files" there becomes "{1?# файл|# файла|# файлов}"); the words around it never have to agree with a number.
 */
fun counted(n: Int, one: String, many: String): String = if (n == 1) "1 $one" else "$n $many"
