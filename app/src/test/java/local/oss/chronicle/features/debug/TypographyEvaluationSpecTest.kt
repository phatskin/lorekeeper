package local.oss.chronicle.features.debug

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class TypographyEvaluationSpecTest {

    @Test
    fun semanticSizesMatchC1RolesAndRemainPositive() {
        assertThat(TypographyEvaluationSpec.screenTitleSp).isEqualTo(24f)
        assertThat(TypographyEvaluationSpec.sectionTitleSp).isEqualTo(22f)
        assertThat(TypographyEvaluationSpec.bookTitleSp).isEqualTo(16f)
        assertThat(TypographyEvaluationSpec.metadataSp).isEqualTo(14f)
        assertThat(TypographyEvaluationSpec.statusSp).isEqualTo(12f)
        assertThat(TypographyEvaluationSpec.buttonSp).isEqualTo(14f)
        assertThat(
            listOf(
                TypographyEvaluationSpec.screenTitleSp,
                TypographyEvaluationSpec.sectionTitleSp,
                TypographyEvaluationSpec.bookTitleSp,
                TypographyEvaluationSpec.metadataSp,
                TypographyEvaluationSpec.statusSp,
                TypographyEvaluationSpec.buttonSp,
            ).all { it > 0f },
        ).isTrue()
    }

    @Test
    fun specimenCoversChronicleContentAndCandidateSet() {
        assertThat(TypographyEvaluationSpec.candidateNames).containsExactly(
            "Atkinson Hyperlegible Next",
            "Inter",
            "Manrope (current C1)",
            "Roboto",
        ).inOrder()
        assertThat(TypographyEvaluationSpec.specimenContent).containsAtLeast(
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
    }

    @Test
    fun fontScaleReviewIncludesRequestedAndroidScalePoints() {
        assertThat(TypographyEvaluationSpec.fontScalePercentages)
            .containsExactly(100, 130, 160, 200)
            .inOrder()
    }
}
