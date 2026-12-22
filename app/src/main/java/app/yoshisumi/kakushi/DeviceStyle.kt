package app.yoshisumi.kakushi

// A024 is Phone (3). Do not infer Nothing OS from the Android API level:
// custom ROMs and other Nothing models should keep the standard interface.
private val nothing5 = Regex(
    """^(?:(?:Metroid[-_])?C5\.\d+|Nothing\s*OS\s*C?5(?:\.\d+)*)(?=[\-.\s]|$)""",
    RegexOption.IGNORE_CASE,
)

internal fun supportsNothing(brand: String, model: String, display: String): Boolean =
    brand.trim().equals("Nothing", true) &&
        model.trim().uppercase() in setOf("A024", "PHONE (3)", "NOTHING PHONE (3)") &&
        nothing5.containsMatchIn(display.trim())
