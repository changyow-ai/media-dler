package com.changyow.mediadler.ui.search

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import coil.compose.AsyncImage
import com.changyow.mediadler.ShareReceiverActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.core.extract.SpecialSources
import com.changyow.mediadler.core.model.SearchItem
import com.changyow.mediadler.core.repo.SeriesSearch
import com.changyow.mediadler.ui.common.ScreenHeader

@Composable
internal fun SeriesSearchScreen(search: SeriesSearch = LocalContext.current.appContainer.seriesSearch) {
    val context = LocalContext.current
    val model: SeriesSearchViewModel = viewModel(factory = viewModelFactory {
        initializer { SeriesSearchViewModel(search) }
    })
    val state = model.state.collectAsStateWithLifecycle().value
    val focus = LocalFocusManager.current
    fun submit() {
        focus.clearFocus()
        model.submit()
    }

    BoxWithConstraints(Modifier.fillMaxSize().statusBarsPadding(), contentAlignment = Alignment.TopCenter) {
        val compact = maxWidth < 360.dp || LocalDensity.current.fontScale > 1.3f
        Column(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
            if (this@BoxWithConstraints.maxHeight >= 360.dp) ScreenHeader("搜尋")
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = state.input,
                    onValueChange = model::edit,
                    modifier = Modifier.weight(1f).semantics { contentDescription = "片名" },
                    singleLine = true,
                    placeholder = { Text("片名") },
                    trailingIcon = {
                        if (state.input.isNotEmpty()) {
                            IconButton(onClick = { model.edit("") }) {
                                Icon(Icons.Default.Close, contentDescription = "清除")
                            }
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { submit() }),
                    shape = MaterialTheme.shapes.medium,
                )
                Button(onClick = ::submit, enabled = state.input.isNotBlank(), modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("搜尋")
                }
            }
            val sites = SpecialSources.searchableSites
            ScrollableTabRow(
                selectedTabIndex = sites.indexOf(state.site),
                edgePadding = 8.dp,
                containerColor = MaterialTheme.colorScheme.background,
            ) {
                sites.forEach { site ->
                    Tab(
                        selected = site == state.site,
                        onClick = {
                            focus.clearFocus()
                            model.selectSite(site)
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(site.displayName, modifier = Modifier.padding(12.dp))
                    }
                }
            }
            val results = state.results ?: return@Column
            LazyColumn(
                state = results.scroll,
                modifier = Modifier.fillMaxSize().imePadding(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val page = results.page
                if (page != null) {
                    items(page.items, key = { it.id }) { item ->
                        SearchRow(item, compact) {
                            context.startActivity(
                                Intent(context, ShareReceiverActivity::class.java)
                                    .putExtra(Intent.EXTRA_TEXT, item.catalogUrl),
                            )
                        }
                        HorizontalDivider(Modifier.padding(horizontal = 20.dp))
                    }
                }
                item {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val total = page?.total
                        when {
                            state.loading -> CircularProgressIndicator(Modifier.semantics { contentDescription = "載入中" })
                            results.error != null -> {
                                Text(results.error.description, color = MaterialTheme.colorScheme.error)
                                TextButton(onClick = model::loadMoreOrRetry) { Text("重試") }
                            }
                            page == null -> error("Missing search results")
                            page.items.isEmpty() -> Text("找不到符合的影片")
                            page.next != null -> TextButton(onClick = model::loadMoreOrRetry) { Text("載入更多") }
                            total != null && total > page.items.size -> Text("已顯示 ${page.items.size} 筆，共 $total 筆")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchRow(item: SearchItem, compact: Boolean, onSelectEpisodes: () -> Unit) {
    val selectEpisodes = @Composable {
        OutlinedButton(
            onClick = onSelectEpisodes,
            modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "選取《${item.title}》集數" },
        ) { Text("選集") }
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
        verticalAlignment = if (compact) Alignment.Top else Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(
            modifier = Modifier.size(width = 72.dp, height = 108.dp),
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(Icons.Default.Videocam, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                item.thumbnailUrl?.let {
                    AsyncImage(it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                }
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(item.title, style = MaterialTheme.typography.titleMedium)
            val details = listOfNotNull(item.year, item.genre).joinToString(" · ")
            if (details.isNotEmpty()) {
                Text(details, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            item.progress?.let {
                Text("站方標示「$it」", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (compact) selectEpisodes()
        }
        if (!compact) selectEpisodes()
    }
}
