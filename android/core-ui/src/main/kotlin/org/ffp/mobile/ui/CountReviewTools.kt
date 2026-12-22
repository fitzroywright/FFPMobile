package org.ffp.mobile.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.ffp.mobile.auth.*
import org.ffp.mobile.network.CountState

@Composable
internal fun CountReviewTools(
    source: DraftSource, account: AccountSession, state: CountState?,
    retained: List<RetainedCount>, allowReturn: Boolean, reload: () -> Unit
) {
    var reviewing by remember { mutableStateOf(false) }
    var returning by remember { mutableStateOf(false) }
    var reason by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val scope=rememberCoroutineScope()
    if (state?.status=="Returned") Text("Returned for correction · "+state.reason.orEmpty(),fontSize=14.sp)
    if (retained.isNotEmpty() || (state?.canReturn==true && allowReturn)) {
        Row {
            if (retained.isNotEmpty()) TextButton(onClick={ reviewing=true }) { Text("Review retained counts") }
            if (allowReturn && state?.canReturn==true) TextButton(onClick={ returning=true }) {
                Text("Return for correction")
            }
        }
    }
    if (reviewing) AlertDialog(onDismissRequest={ reviewing=false },title={ Text("Earlier draft") },
        text={
            Column {
                Text("Check these entries against the current sheet. Re-enter verified quantities only.")
                LazyColumn(Modifier.heightIn(max=340.dp)) {
                    items(retained) { row ->
                        Text(row.item.identification()+" · "+row.quantity,Modifier.padding(vertical=6.dp))
                        HorizontalDivider()
                    }
                }
            }
        },confirmButton={ TextButton(onClick={ reviewing=false }) { Text("Close") } })
    if (returning && state!=null && allowReturn) AlertDialog(
        onDismissRequest={ if (!busy) returning=false },title={ Text("Return submission "+state.sequence+"?") },
        text={
            Column {
                Text("Sheet "+state.number+" will require a corrected submission. Its history will be preserved.")
                OutlinedTextField(reason,{ reason=it.filterNot(Char::isISOControl).take(400) },
                    enabled=!busy,label={ Text("Reason for correction") },maxLines=4)
                if (failed) Text("Return not confirmed. Refresh and check access before retrying.")
            }
        },confirmButton={
            TextButton(enabled=!busy && reason.isNotBlank(),onClick={
                busy=true
                scope.launch {
                    try {
                        source.returnSheet(account,state,reason)
                        returning=false
                        reload()
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { failed=true }
                    finally { busy=false }
                }
            }) { Text("Return") }
        },dismissButton={ TextButton(enabled=!busy,onClick={ returning=false }) { Text("Cancel") } })
}

@Composable
internal fun ClosedSheets(states: Collection<CountState>) {
    var show by remember { mutableStateOf(false) }
    val closed=states.filter { it.closed }
    if (closed.isEmpty()) return
    TextButton(onClick={ show=true }) { Text("Posted or locked ("+closed.size+")") }
    if (show) AlertDialog(onDismissRequest={ show=false },title={ Text("Read-only sheets") },
        text={ LazyColumn(Modifier.heightIn(max=340.dp)) {
            items(closed.sortedByDescending { it.sheetId }) { state ->
                Text(state.number+" · "+state.status,Modifier.padding(vertical=6.dp))
            }
        } },confirmButton={ TextButton(onClick={ show=false }) { Text("Close") } })
}
