package local.oss.chronicle.features.currentlyplaying

import android.view.View
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.AppBarLayout

internal object ReturnToPlayerUi {
    fun visibility(controlsVisible: Boolean): Int =
        if (controlsVisible) View.GONE else View.VISIBLE

    fun scrollToPlayer(
        appBarLayout: AppBarLayout,
        tracks: RecyclerView,
    ) {
        appBarLayout.setExpanded(true, true)
        tracks.smoothScrollToPosition(0)
    }
}
