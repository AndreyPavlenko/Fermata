package me.aap.fermata.ui.component

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.LocalUriHandler
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.donate
import fermata.shared.generated.resources.donate_failed
import fermata.shared.generated.resources.donate_text
import fermata.shared.generated.resources.nav_cancel
import fermata.shared.generated.resources.ok
import me.aap.fermata.core.util.Log
import org.jetbrains.compose.resources.stringResource

private const val PAYPAL_URL = "https://www.paypal.com/donate/?hosted_button_id=NP5Q3YDSCJ98N"
private const val YOOMONEY_URL = "https://yoomoney.ru/to/410014661137336"

@Composable
fun DonateDialog(onDismiss: () -> Unit) {
	val uri = LocalUriHandler.current
	var failed by remember { mutableStateOf(false) }
	val ru = LocalLocale.current.run { language == "ru" || region == "RU" }
	val wallets = listOfNotNull("PayPal" to PAYPAL_URL, ("ЮMoney" to YOOMONEY_URL).takeIf { ru })
	AlertDialog(
		onDismissRequest = onDismiss,
		confirmButton = {
			if (failed) {
				TextButton(onDismiss) { Text(stringResource(Res.string.ok)) }
			} else {
				wallets.forEach { (name, url) ->
					TextButton({
						runCatching { uri.openUri(url) }
							.onSuccess { onDismiss() }
							.onFailure {
								Log.w(it) { "Failed to open $url" }
								failed = true
							}
					}) { Text(name) }
				}
			}
		},
		dismissButton = if (failed) null else ({ TextButton(onDismiss) { Text(stringResource(Res.string.nav_cancel)) } }),
		title = { Text(stringResource(Res.string.donate)) },
		text = { Text(stringResource(if (failed) Res.string.donate_failed else Res.string.donate_text)) }
	)
}
