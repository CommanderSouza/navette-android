package local.navette.android

import android.os.Environment
import android.text.format.DateUtils
import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.Calendar
import kotlinx.coroutines.delay
import local.escale.theme.EscaleTheme
import local.escale.theme.rounded
import local.navette.sync.Event

/** A Material Symbols (Rounded) icon from res/drawable/sym_*. */
@Composable
fun Sym(@DrawableRes id: Int, description: String? = null, modifier: Modifier = Modifier, tint: Color = Color.Unspecified) {
    Icon(painterResource(id), description, modifier, tint = if (tint == Color.Unspecified) androidx.compose.material3.LocalContentColor.current else tint)
}

/** An icon on a coloured shape, the badge used for folders, activity and states. */
@Composable
fun Badge(@DrawableRes icon: Int, container: Color, content: Color, shape: Shape = CircleShape, size: Dp = 40.dp,
          iconSize: Dp = 22.dp, modifier: Modifier = Modifier) {
    Box(modifier.size(size).clip(shape).background(container), contentAlignment = Alignment.Center) {
        Sym(icon, null, Modifier.size(iconSize), content)
    }
}

/** The time now, ticking every [every] ms, so "2 minutes ago" stays true on screen. */
@Composable
fun now(every: Long = 30_000): Long {
    var time by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(every)
            time = System.currentTimeMillis()
        }
    }
    return time
}

fun ago(time: Long, now: Long): String =
    if (now - time < 60_000) "just now" else DateUtils.getRelativeTimeSpanString(time, now, DateUtils.MINUTE_IN_MILLIS).toString()

fun shortPath(path: String): String {
    val root = Environment.getExternalStorageDirectory().path
    return when {
        path == root -> "Phone"
        path.startsWith("$root/") -> path.removePrefix("$root/")
        else -> path
    }
}

/** How each kind of file action looks: icon, colours and words. */
data class KindStyle(@DrawableRes val icon: Int, val container: Color, val content: Color, val verb: String)

@Composable
fun styleOf(kind: Event.Kind, created: Boolean): KindStyle {
    val c = MaterialTheme.colorScheme
    return when (kind) {
        Event.Kind.Download -> KindStyle(R.drawable.sym_cloud_download_fill1, c.primaryContainer, c.onPrimaryContainer,
            if (created) "New here" else "Updated here")
        Event.Kind.Upload -> KindStyle(R.drawable.sym_cloud_upload_fill1, c.tertiaryContainer, c.onTertiaryContainer,
            if (created) "New on the server" else "Updated on the server")
        Event.Kind.DeletedHere -> KindStyle(R.drawable.sym_delete_fill1, c.errorContainer, c.onErrorContainer, "Deleted here")
        Event.Kind.DeletedThere -> KindStyle(R.drawable.sym_delete_fill1, c.errorContainer, c.onErrorContainer, "Deleted on the server")
        Event.Kind.Merged -> KindStyle(R.drawable.sym_merge, c.secondaryContainer, c.onSecondaryContainer, "Merged")
        Event.Kind.Conflict -> KindStyle(R.drawable.sym_file_copy_fill1, c.secondaryContainer, c.onSecondaryContainer, "Kept both")
        Event.Kind.Error -> KindStyle(R.drawable.sym_error_fill1, c.error, c.onError, "Error")
        Event.Kind.Info -> KindStyle(R.drawable.sym_visibility_off, c.surfaceContainerHighest, c.onSurfaceVariant, "Not synced")
    }
}

/** The overall state of a pair or of everything, for the hero card. */
enum class Mood { Busy, Good, Waiting, Offline, Problem, Paused }

@Composable
private fun moodColors(mood: Mood): Pair<Color, Color> {
    val c = MaterialTheme.colorScheme
    return when (mood) {
        Mood.Busy -> c.primaryContainer to c.onPrimaryContainer
        Mood.Good -> c.tertiaryContainer to c.onTertiaryContainer
        Mood.Waiting, Mood.Paused, Mood.Offline -> c.surfaceContainerHighest to c.onSurface
        Mood.Problem -> c.errorContainer to c.onErrorContainer
    }
}

@DrawableRes
private fun moodIcon(mood: Mood) = when (mood) {
    Mood.Busy -> R.drawable.sym_sync
    Mood.Good -> R.drawable.sym_cloud_done_fill1
    Mood.Waiting -> R.drawable.sym_schedule
    Mood.Offline -> R.drawable.sym_cloud_off
    Mood.Problem -> R.drawable.sym_sync_problem
    Mood.Paused -> R.drawable.sym_pause
}

/**
 * The big status card: a turning cookie shape while syncing, the state in large type, what is
 * moving now, and a wavy progress bar.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HeroCard(mood: Mood, title: String, body: String, progress: Float?, modifier: Modifier = Modifier) {
    val (container, content) = moodColors(mood)
    val animatedContainer by animateColorAsState(container, label = "hero")
    val spin = rememberInfiniteTransition(label = "spin")
    val angle by spin.animateFloat(0f, 360f, infiniteRepeatable(tween(6000, easing = LinearEasing), RepeatMode.Restart), label = "angle")
    val iconAngle by spin.animateFloat(360f, 0f, infiniteRepeatable(tween(1400, easing = LinearEasing), RepeatMode.Restart), label = "icon")
    Card(modifier.fillMaxWidth(), shape = rounded(28.dp),
        colors = CardDefaults.cardColors(containerColor = animatedContainer, contentColor = content)) {
        Column(Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val c = MaterialTheme.colorScheme
                val (shapeColor, iconColor) = when (mood) {
                    Mood.Busy -> c.primary to c.onPrimary
                    Mood.Good -> c.tertiary to c.onTertiary
                    Mood.Problem -> c.error to c.onError
                    else -> c.secondary to c.onSecondary
                }
                Box(Modifier.size(64.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(64.dp).graphicsLayer { rotationZ = if (mood == Mood.Busy) angle else 0f }
                        .clip(MaterialShapes.Cookie9Sided.toShape()).background(shapeColor))
                    Sym(moodIcon(mood), null, Modifier.size(30.dp).graphicsLayer { rotationZ = if (mood == Mood.Busy) iconAngle else 0f }, iconColor)
                }
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (body.isNotEmpty()) {
                        Text(body, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp))
                    }
                }
            }
            if (mood == Mood.Busy) {
                Spacer(Modifier.size(16.dp))
                if (progress == null) {
                    LinearWavyProgressIndicator(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.primary)
                } else {
                    LinearWavyProgressIndicator({ progress }, Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

/** A section title in the list, M3 style: small, coloured, with room above. */
@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.SemiBold, modifier = modifier.padding(start = 4.dp, top = 20.dp, bottom = 8.dp))
}

/** Corners of one item in a segmented group: round at the ends, tight in between. */
fun segment(index: Int, count: Int): Shape {
    val big = EscaleTheme.scaled(20.dp)
    val small = EscaleTheme.scaled(4.dp)
    return RoundedCornerShape(
        topStart = if (index == 0) big else small, topEnd = if (index == 0) big else small,
        bottomStart = if (index == count - 1) big else small, bottomEnd = if (index == count - 1) big else small,
    )
}

private fun dayLabel(context: android.content.Context, time: Long, now: Long): String {
    fun day(t: Long) = Calendar.getInstance().apply { timeInMillis = t }.let { it.get(Calendar.YEAR) * 1000 + it.get(Calendar.DAY_OF_YEAR) }
    return when (day(now) - day(time)) {
        0 -> "Today"
        1 -> "Yesterday"
        else -> DateUtils.formatDateTime(context, time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY)
    }
}

/** The activity, newest first, in one segmented group per day. */
fun LazyListScope.activity(context: android.content.Context, entries: List<LogEntry>, showPair: Boolean, now: Long, limit: Int = 300) {
    val days = entries.asReversed().take(limit).groupBy { dayLabel(context, it.time, now) }
    for ((day, list) in days) {
        item(key = "day-$day") { SectionTitle(day) }
        items(list.size, key = { "log-${list[it].id}" }) { index ->
            LogRow(list[index], showPair, segment(index, list.size), Modifier.padding(bottom = 2.dp).animateItem())
        }
    }
}

@Composable
fun LogRow(entry: LogEntry, showPair: Boolean, shape: Shape, modifier: Modifier = Modifier) {
    val style = styleOf(entry.kind, entry.created)
    Surface(modifier.fillMaxWidth(), shape = shape, color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Badge(style.icon, style.container, style.content)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                // A notice has no file: its text is the line.
                val name = entry.path.substringAfterLast('/').ifEmpty { entry.detail }
                val folder = entry.path.substringBeforeLast('/', "")
                Text(name, style = MaterialTheme.typography.bodyLarge, maxLines = if (entry.path.isEmpty()) 3 else 1,
                    overflow = TextOverflow.Ellipsis)
                val what = when {
                    entry.path.isEmpty() -> "Note"
                    entry.detail.isNotEmpty() && entry.kind != Event.Kind.DeletedHere -> entry.detail
                    else -> style.verb
                }
                Text(what, style = MaterialTheme.typography.bodyMedium, color = style.content.takeIf { entry.kind == Event.Kind.Error }
                    ?: MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val place = listOfNotNull(entry.pair.takeIf { showPair }, folder.ifEmpty { null }).joinToString(" › ")
                val time = DateUtils.formatDateTime(androidx.compose.ui.platform.LocalContext.current, entry.time, DateUtils.FORMAT_SHOW_TIME)
                Text(listOf(place, time).filter { it.isNotEmpty() }.joinToString(" · "), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.outline, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** An empty state: a soft shape with an icon and a line of text. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun Empty(@DrawableRes icon: Int, text: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Badge(icon, MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer,
            MaterialShapes.Cookie6Sided.toShape(), 72.dp, 32.dp)
        Text(text, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
