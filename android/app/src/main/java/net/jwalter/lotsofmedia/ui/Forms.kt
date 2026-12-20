package net.jwalter.lotsofmedia.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp

/** A grouped settings section with header and footer, like an iOS Form section. */
@Composable
fun FormSection(header: String? = null, footer: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        header?.let { Text(it.uppercase(), color = Cinema.muted, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(start = 12.dp, bottom = 6.dp)) }
        Column(Modifier.fillMaxWidth().cardShape(RoundedCornerShape(12.dp)), content = content)
        footer?.let { Text(it, color = Cinema.muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 6.dp)) }
    }
}

@Composable
fun FormDivider() = HorizontalDivider(color = Cinema.border, modifier = Modifier.padding(start = 16.dp))

@Composable
fun FormRow(title: String, subtitle: String? = null, icon: ImageVector? = null, value: String? = null, checked: Boolean = false,
            chevron: Boolean = false, color: Color = Color.White, enabled: Boolean = true, onClick: (() -> Unit)? = null,
            trailing: (@Composable () -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().let { if (onClick != null && enabled) it.clickable(onClick = onClick) else it }.padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        icon?.let { Icon(it, null, tint = if (color == Color.White) Cinema.accent else color, modifier = Modifier.size(22.dp)); Spacer(Modifier.width(14.dp)) }
        Column(Modifier.weight(1f)) {
            Text(title, color = if (enabled) color else Cinema.muted)
            subtitle?.let { Text(it, color = Cinema.muted, style = MaterialTheme.typography.bodySmall) }
        }
        value?.let { Text(it, color = Cinema.muted, maxLines = 1) }
        if (checked) Icon(Icons.Default.Check, "Selected", tint = Cinema.accent)
        trailing?.invoke()
        if (chevron) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Cinema.muted)
    }
}

@Composable
fun FormToggle(title: String, checked: Boolean, subtitle: String? = null, onChange: (Boolean) -> Unit) {
    FormRow(title, subtitle, onClick = { onChange(!checked) }) {
        Switch(checked = checked, onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedTrackColor = Cinema.accent, checkedThumbColor = Color.White))
    }
}

@Composable
fun FormField(value: String, onChange: (String) -> Unit, placeholder: String, secret: Boolean = false, keyboard: KeyboardType = KeyboardType.Text) {
    TextField(
        value = value, onValueChange = onChange, placeholder = { Text(placeholder, color = Cinema.muted) }, singleLine = true,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else keyboard, autoCorrectEnabled = false),
        colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
            disabledContainerColor = Color.Transparent, focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
            cursorColor = Cinema.accent),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
fun FormColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
}
