package com.moviebox.tv.livetv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Select Country Dialog (Alphabetical, AnyFilm TV pinned at top, India & India Geo-Locked in natural position).
 * D-pad optimized: jumps directly to the currently selected country and prevents focus traps in the search field.
 */
@Composable
fun SelectCountryDialog(
    currentSelectedCode: String,
    onDismiss: () -> Unit,
    onSelectCountry: (CountryItem) -> Unit
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val appIcon = remember(context) {
        try {
            context.packageManager.getApplicationIcon(context.packageName)
        } catch (_: Exception) {
            null
        }
    }
    var countries by remember { mutableStateOf<List<CountryItem>>(cachedCountries ?: emptyList()) }
    var isLoading by remember { mutableStateOf(countries.isEmpty()) }
    var countrySearch by remember { mutableStateOf("") }

    val listState = rememberLazyListState()
    val selectedRowFocus = remember { FocusRequester() }
    val clearSearchFocus = remember { FocusRequester() }
    var initialFocused by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (countries.isEmpty()) {
            try {
                countries = withContext(Dispatchers.IO) { fetchCountriesList() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            } finally {
                isLoading = false
            }
        }
    }

    val filtered = remember(countries, countrySearch) {
        if (countrySearch.isBlank()) {
            countries
        } else {
            countries.filter {
                it.name.contains(countrySearch, ignoreCase = true) ||
                    it.code.contains(countrySearch, ignoreCase = true)
            }
        }
    }

    // Jump to and focus the currently selected country when the dialog opens
    LaunchedEffect(isLoading, filtered.size) {
        if (!isLoading && filtered.isNotEmpty() && !initialFocused && countrySearch.isBlank()) {
            val targetIdx = filtered.indexOfFirst { it.code == currentSelectedCode }.coerceAtLeast(0)
            listState.scrollToItem((targetIdx - 2).coerceAtLeast(0))
            delay(80)
            runCatching { selectedRowFocus.requestFocus() }
            initialFocused = true
        }
    }

    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth(0.9f)
                .fillMaxHeight(0.85f),
            colors = CardDefaults.cardColors(containerColor = ObsidianCard),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(20.dp)
            ) {
                Text(
                    text = "Select Country",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary
                )

                Spacer(modifier = Modifier.height(12.dp))

                OutlinedTextField(
                    value = countrySearch,
                    onValueChange = { countrySearch = it },
                    placeholder = { Text("Search country...", color = TextSecondary, fontSize = 13.sp) },
                    singleLine = true,
                    trailingIcon = {
                        if (countrySearch.isNotEmpty()) {
                            var clearFocused by remember { mutableStateOf(false) }
                            IconButton(
                                onClick = { countrySearch = "" },
                                modifier = Modifier
                                    .focusRequester(clearSearchFocus)
                                    .onFocusChanged { clearFocused = it.isFocused }
                                    .border(
                                        width = if (clearFocused) 2.dp else 0.dp,
                                        color = if (clearFocused) CinematicRed else Color.Transparent,
                                        shape = CircleShape
                                    )
                            ) {
                                Icon(Icons.Filled.Close, contentDescription = "Clear", tint = TextSecondary)
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            when (event.nativeKeyEvent.keyCode) {
                                android.view.KeyEvent.KEYCODE_DPAD_DOWN -> {
                                    focusManager.moveFocus(FocusDirection.Down)
                                    true
                                }
                                android.view.KeyEvent.KEYCODE_DPAD_UP -> {
                                    focusManager.moveFocus(FocusDirection.Up)
                                    true
                                }
                                android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> {
                                    if (countrySearch.isNotEmpty()) {
                                        runCatching { clearSearchFocus.requestFocus() }
                                        true
                                    } else {
                                        false
                                    }
                                }
                                else -> false
                            }
                        },
                    shape = RoundedCornerShape(10.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = CinematicRed,
                        unfocusedBorderColor = Color.DarkGray,
                        focusedContainerColor = Color.Black.copy(alpha = 0.3f),
                        unfocusedContainerColor = Color.Black.copy(alpha = 0.3f),
                        focusedTextColor = TextPrimary,
                        unfocusedTextColor = TextPrimary
                    )
                )

                Spacer(modifier = Modifier.height(12.dp))

                if (isLoading) {
                    Box(modifier = Modifier.fillMaxSize().weight(1f), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = CinematicRed, modifier = Modifier.size(32.dp))
                    }
                } else {
                    val selectedIdx = remember(filtered, currentSelectedCode) {
                        filtered.indexOfFirst { it.code == currentSelectedCode }.coerceAtLeast(0)
                    }
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        itemsIndexed(
                            filtered,
                            key = { index, country -> "${country.code}_${country.name}_$index" }
                        ) { index, country ->
                            val isSelected = currentSelectedCode == country.code
                            val isFocusTarget = index == selectedIdx
                            var rowFocused by remember { mutableStateOf(false) }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(if (isFocusTarget) Modifier.focusRequester(selectedRowFocus) else Modifier)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(
                                        when {
                                            rowFocused -> CinematicRed.copy(alpha = 0.28f)
                                            isSelected -> CinematicRed.copy(alpha = 0.15f)
                                            else -> Color.Transparent
                                        }
                                    )
                                    .onFocusChanged { rowFocused = it.isFocused }
                                    .border(
                                        width = if (rowFocused) 2.dp else 0.dp,
                                        color = if (rowFocused) CinematicRed else Color.Transparent,
                                        shape = RoundedCornerShape(8.dp)
                                    )
                                    .clickable { onSelectCountry(country) }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    if (country.code == "AF") {
                                        AsyncImage(
                                            model = appIcon ?: com.moviebox.tv.R.drawable.icon,
                                            contentDescription = "AnyFilm TV",
                                            modifier = Modifier.size(24.dp).clip(CircleShape),
                                            contentScale = ContentScale.Crop
                                        )
                                    } else {
                                        Text(
                                            text = country.flag ?: "🌐",
                                            fontSize = 20.sp
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Text(
                                        text = country.name,
                                        fontSize = 15.sp,
                                        color = if (isSelected) CinematicRed else TextPrimary,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Text(
                                    text = country.code,
                                    fontSize = 13.sp,
                                    color = TextSecondary,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    var closeFocused by remember { mutableStateOf(false) }
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .onFocusChanged { closeFocused = it.isFocused }
                            .border(
                                width = if (closeFocused) 2.dp else 0.dp,
                                color = if (closeFocused) CinematicRed else Color.Transparent,
                                shape = RoundedCornerShape(8.dp)
                            )
                    ) {
                        Text(
                            text = "Close",
                            color = if (closeFocused) TextPrimary else CinematicRed,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                    }
                }
            }
        }
    }
}
