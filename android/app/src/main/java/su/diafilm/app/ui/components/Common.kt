package su.diafilm.app.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.SubcomposeAsyncImage
import coil.request.ImageRequest
import androidx.compose.ui.platform.LocalContext
import su.diafilm.app.R
import su.diafilm.app.ui.theme.Dia
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Кликабельность с заметной подсветкой фокуса — для пульта ТВ
 * (увеличение + янтарная рамка) и обычным нажатием на телефоне.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.dfClickable(
    shape: Shape = RoundedCornerShape(10.dp),
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
): Modifier {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val scale by animateFloatAsState(if (focused) 1.06f else 1f, label = "focusScale")
    return this
        .graphicsLayer { scaleX = scale; scaleY = scale }
        .then(if (focused) Modifier.border(3.dp, Dia.Amber, shape) else Modifier)
        .clip(shape)
        .combinedClickable(
            interactionSource = interaction,
            indication = LocalIndication.current,
            onLongClick = onLongClick,
            onClick = onClick,
        )
}

/** Карточка диафильма: превью в «рамке плёнки», название, год/дата. */
@Composable
fun FilmCard(
    title: String,
    thumb: Any?,
    subtitle: String?,
    modifier: Modifier = Modifier,
    badge: String? = null,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    Column(
        modifier
            .dfClickable(onLongClick = onLongClick, onClick = onClick)
            .background(Dia.Surface)
            .padding(6.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(4f / 3f)
                .clip(RoundedCornerShape(6.dp))
                .background(Dia.FilmBase),
        ) {
            val ctx = LocalContext.current
            SubcomposeAsyncImage(
                model = ImageRequest.Builder(ctx).data(thumb).size(400, 300).build(),
                contentDescription = title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                loading = { PerforationPlaceholder() },
                error = { PerforationPlaceholder() },
            )
            if (badge != null) {
                Text(
                    badge,
                    style = MaterialTheme.typography.labelSmall,
                    color = Dia.Cream,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(4.dp)
                        .background(Dia.Red, RoundedCornerShape(4.dp))
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        AutoSizeText(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = Dia.Cream,
            maxLines = 3,
            minLines = 2,
        )
        if (subtitle != null) {
            Spacer(Modifier.height(2.dp))
            AutoSizeText(subtitle, style = MaterialTheme.typography.labelSmall, color = Dia.Muted, maxLines = 1)
        }
    }
}

/** Лёгкая заглушка вместо превью: строка перфорации (без анимации — дёшево для ТВ). */
@Composable
fun PerforationPlaceholder() {
    Box(Modifier.fillMaxSize().background(Dia.FilmBase), contentAlignment = Alignment.Center) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            repeat(5) {
                Box(Modifier.size(8.dp, 6.dp).background(Color(0xFF4A3524), RoundedCornerShape(2.dp)))
            }
        }
    }
}

@Composable
fun ErrorBox(message: String, onRetry: (() -> Unit)?) {
    Column(
        Modifier.fillMaxWidth().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Плёнку заело…", style = MaterialTheme.typography.titleLarge, color = Dia.Amber)
        Spacer(Modifier.height(6.dp))
        Text(message, color = Dia.Muted, textAlign = TextAlign.Center)
        if (onRetry != null) {
            Spacer(Modifier.height(12.dp))
            Button(onClick = onRetry) { Text("Повторить") }
        }
    }
}

@Composable
fun DiceIcon(modifier: Modifier = Modifier) =
    androidx.compose.material3.Icon(painterResource(R.drawable.ic_dice), contentDescription = "Случайный", modifier = modifier)

private val dateFmt = SimpleDateFormat("d.MM.yyyy", Locale("ru"))
fun formatDate(ms: Long): String? = if (ms <= 0) null else dateFmt.format(Date(ms))

fun filmSubtitle(year: Int?, added: Long): String? = when {
    year != null -> "$year г."
    else -> formatDate(added)?.let { "добавлен $it" }
}
