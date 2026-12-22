package app.yoshisumi.kakushi

import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException

// File.exists() also reports false for access failures and broken links.
// Only verified absence can select defaults or allow a first write.
internal fun File.openSetting(): FileInputStream? = try {
    inputStream()
} catch (e: FileNotFoundException) {
    if (absoluteFile.parentFile?.list()?.contains(name) == false) null else throw e
}
