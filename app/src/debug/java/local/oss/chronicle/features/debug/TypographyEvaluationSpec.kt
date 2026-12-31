package local.oss.chronicle.features.debug

/** Stable, testable contract for the temporary C1.1 specimen. */
internal object TypographyEvaluationSpec {
    // These mirror the Material 3 roles used by C1, without changing production tokens.
    const val screenTitleSp = 24f
    const val sectionTitleSp = 22f
    const val bookTitleSp = 16f
    const val metadataSp = 14f
    const val statusSp = 12f
    const val buttonSp = 14f

    val fontScalePercentages = listOf(100, 130, 160, 200)

    val specimenContent = listOf(
        "Continue Listening",
        "The Dungeon Anarchist's Cookbook",
        "Matt Dinniman",
        "Chapter 23",
        "7h 42m remaining",
        "Downloading",
        "426 MB of 684 MB (62%)",
        "Offline",
        "Your downloads are still available",
        "Download",
        "Play",
        "Il1   O0   rn m   cl d   5S   8B",
    )

    val candidateNames = listOf(
        "Atkinson Hyperlegible Next",
        "Inter",
        "Manrope (current C1)",
        "Roboto",
    )
}
