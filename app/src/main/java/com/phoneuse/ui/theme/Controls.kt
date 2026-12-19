package com.phoneuse.ui.theme

import com.phoneuse.i18n.tr
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.remember
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The boards' `.ib`: a 44dp round transparent icon button. */
@Composable
fun IconBtn(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = pu.text,
    iconSize: Dp = 22.dp,
    enabled: Boolean = true,
) {
    Box(
        modifier
            .size(44.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = if (enabled) tint else tint.copy(alpha = 0.4f), modifier = Modifier.size(iconSize))
    }
}

@Composable
fun SendCircle(onClick: () -> Unit, enabled: Boolean, modifier: Modifier = Modifier, size: Dp = 44.dp) {
    val fill by animateColorAsState(if (enabled) pu.primary else pu.segmentBg, label = "sendFill")
    val arrow by animateColorAsState(if (enabled) pu.onPrimary else pu.textSub, label = "sendArrow")
    Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .background(fill)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = tr("Send", "보내기") },
        contentAlignment = Alignment.Center,
    ) {
        Icon(PuIcons.Send, null, tint = arrow, modifier = Modifier.size(if (size < 44.dp) 18.dp else 22.dp))
    }
}

@Composable
fun StopCircle(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(pu.danger)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = tr("Stop", "중단") },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(15.dp).clip(RoundedCornerShape(4.dp)).background(pu.onPrimary))
    }
}

/** The track and thumb move together when the setting changes. */
@Composable
fun PuSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    width: Dp = 44.dp,
    height: Dp = 26.dp,
    enabled: Boolean = true,
) {
    val knob = height - 6.dp
    val bg by animateColorAsState(if (checked) pu.accent else pu.switchOff, label = "switchBg")
    val x by animateDpAsState(if (checked) width - knob - 3.dp else 3.dp, label = "switchKnob")
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clip(CircleShape)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(width, height).alpha(if (enabled) 1f else 0.45f)
                .background(bg, CircleShape),
        ) {
            Box(
                Modifier.offset(x = x, y = 3.dp).size(knob)
                    .shadow(2.dp, CircleShape).background(Color.White),
            )
        }
    }
}

/** ModelSheet radio: 20dp ring, a thick accent ring when selected. */
@Composable
fun PuRadio(selected: Boolean, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(20.dp)
            .border(if (selected) 6.dp else 2.dp, if (selected) pu.accent else pu.radioOff, CircleShape),
    )
}

/** The segmented control from ModelSheet (`.seg`). */
@Composable
fun <T> Segmented(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .selectableGroup()
            .clip(CircleShape)
            .background(pu.segmentBg)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for ((value, label) in options) {
            val on = value == selected
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .heightIn(min = 48.dp)
                    .then(if (on) Modifier.shadow(2.dp, CircleShape) else Modifier)
                    .clip(CircleShape)
                    .background(if (on) pu.segmentOn else Color.Transparent)
                    .selectable(selected = on, role = Role.RadioButton, onClick = { onSelect(value) })
                    .padding(horizontal = 6.dp, vertical = 5.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    fontSize = 14.sp,
                    lineHeight = 18.sp,
                    textAlign = TextAlign.Center,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (on) pu.text else pu.text2,
                )
            }
        }
    }
}

/** The orange "빠름" tag next to the model name. */
@Composable
fun FastTag(modifier: Modifier = Modifier) {
    Text(
        tr("Fast", "빠름"),
        modifier = modifier
            .clip(CircleShape)
            .background(pu.accentSoft)
            .padding(horizontal = 7.dp, vertical = 2.dp),
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.SemiBold,
        color = pu.accentText,
    )
}

enum class ButtonKind { PRIMARY, OUTLINE, DANGER }

/** The boards' 48dp card buttons (`.bp` filled with the text colour, `.bo` outlined). */
@Composable
fun PuButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: ButtonKind = ButtonKind.PRIMARY,
    height: Dp = 48.dp,
    radius: Dp = 14.dp,
    enabled: Boolean = true,
    loading: Boolean = false,
    fontSize: Int = 15,
    maxLines: Int = 1,
) {
    val shape = RoundedCornerShape(radius)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val (bg, fg) = when (kind) {
        ButtonKind.PRIMARY -> pu.primary to pu.onPrimary
        ButtonKind.OUTLINE -> pu.surface to pu.text
        ButtonKind.DANGER -> pu.danger to (if (pu.dark) pu.onPrimary else Color.White)
    }
    val fill by animateColorAsState(
        when {
            !enabled && !loading -> pu.segmentBg
            pressed -> androidx.compose.ui.graphics.lerp(bg, fg, 0.12f)
            else -> bg
        },
        label = "buttonFill",
    )
    Box(
        modifier
            .heightIn(min = height)
            .clip(shape)
            .background(fill)
            .then(if (kind == ButtonKind.OUTLINE) Modifier.border(1.dp, pu.inputBorder, shape) else Modifier)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled && !loading,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (loading) {
            CircularProgressIndicator(Modifier.size(20.dp), color = fg, strokeWidth = 2.dp)
        } else {
            Text(
                text, fontSize = fontSize.sp, fontWeight = FontWeight.SemiBold,
                color = if (enabled) fg else pu.textSub, textAlign = TextAlign.Center,
                maxLines = maxLines, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Two equal buttons side by side (`.b2`). */
@Composable
fun ButtonPair(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)
}
