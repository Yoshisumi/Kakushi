package app.yoshisumi.kakushi

// Only these compile-time choices may select native libraries. The on-disk
// value is an application setting, never a name or path from a subscription.
internal enum class Kernel(val id: String) {
    CONCORD("concord"),
    KAKUSU("kakusu"),
}
