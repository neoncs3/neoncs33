package com.neoncs3.xstreamiptv.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.ChildCare
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlaylistPlay
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SportsSoccer
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Theaters
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Stroke
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalConfiguration

private object XStreamColors {
    val background = Color(0xFF070D18)
    val sidebar = Color(0xFF091321)
    val surface = Color(0xFF111E31)
    val surfaceAlt = Color(0xFF172840)
    val blue = Color(0xFF1677FF)
    val sky = Color(0xFF35B8FF)
    val white = Color(0xFFF4F7FC)
    val muted = Color(0xFF9BAAC0)
    val stroke = Color(0xFF263A55)
    val green = Color(0xFF24C878)
}

private data class DemoItem(
    val title: String,
    val subtitle: String,
    val badge: String,
    val icon: ImageVector,
    val colors: List<Color>
)

private data class Destination(
    val title: String,
    val icon: ImageVector
)

private val destinations = listOf(
    Destination("Ana Sayfa", Icons.Filled.Home),
    Destination("Canlı TV", Icons.Filled.LiveTv),
    Destination("Filmler", Icons.Filled.Movie),
    Destination("Diziler", Icons.Filled.Theaters),
    Destination("Favorilerim", Icons.Filled.Favorite),
    Destination("M3U Listeleri", Icons.Filled.PlaylistPlay),
    Destination("Ayarlar", Icons.Filled.Settings)
)

private val liveSamples = listOf(
    DemoItem("TRT 1", "Ulusal yayın", "CANLI", Icons.Filled.LiveTv, listOf(Color(0xFF124B69), Color(0xFF07192E))),
    DemoItem("ATV", "Ulusal yayın", "CANLI", Icons.Filled.LiveTv, listOf(Color(0xFF743C27), Color(0xFF1C172A))),
    DemoItem("Kanal D", "Ulusal yayın", "CANLI", Icons.Filled.LiveTv, listOf(Color(0xFF1D5B82), Color(0xFF0C1B38))),
    DemoItem("NOW", "Ulusal yayın", "CANLI", Icons.Filled.LiveTv, listOf(Color(0xFF604278), Color(0xFF1D1838))),
    DemoItem("Show TV", "Ulusal yayın", "CANLI", Icons.Filled.LiveTv, listOf(Color(0xFF7A3148), Color(0xFF21172D))),
    DemoItem("Star TV", "Ulusal yayın", "CANLI", Icons.Filled.LiveTv, listOf(Color(0xFF435B88), Color(0xFF101C35)))
)

private val movieSamples = listOf(
    DemoItem("Inception", "Bilim Kurgu • 2010", "FİLM", Icons.Filled.Movie, listOf(Color(0xFF14516B), Color(0xFF071A2D))),
    DemoItem("Interstellar", "Bilim Kurgu • 2014", "FİLM", Icons.Filled.Movie, listOf(Color(0xFF536D82), Color(0xFF152236))),
    DemoItem("The Batman", "Aksiyon • 2022", "FİLM", Icons.Filled.Movie, listOf(Color(0xFF7A332A), Color(0xFF1D1420))),
    DemoItem("Joker", "Dram • 2019", "FİLM", Icons.Filled.Movie, listOf(Color(0xFF6C3E64), Color(0xFF1C1930))),
    DemoItem("Dune", "Bilim Kurgu • 2021", "FİLM", Icons.Filled.Movie, listOf(Color(0xFF9B6432), Color(0xFF352338))),
    DemoItem("Avengers", "Aksiyon • 2019", "FİLM", Icons.Filled.Movie, listOf(Color(0xFF295C91), Color(0xFF101C38)))
)

private val seriesSamples = listOf(
    DemoItem("The Last Kingdom", "Dizi • 5 sezon", "DİZİ", Icons.Filled.Theaters, listOf(Color(0xFF74513A), Color(0xFF211B24))),
    DemoItem("Dark", "Dizi • 3 sezon", "DİZİ", Icons.Filled.Theaters, listOf(Color(0xFF3D526A), Color(0xFF101C30))),
    DemoItem("The Expanse", "Dizi • 6 sezon", "DİZİ", Icons.Filled.Theaters, listOf(Color(0xFF315D77), Color(0xFF10192A))),
    DemoItem("Sherlock", "Dizi • 4 sezon", "DİZİ", Icons.Filled.Theaters, listOf(Color(0xFF6C594B), Color(0xFF211A24)))
)

private val categoryFilters = listOf(
    "Tümü" to Icons.Filled.GridView,
    "Canlı TV" to Icons.Filled.LiveTv,
    "Filmler" to Icons.Filled.Movie,
    "Diziler" to Icons.Filled.Theaters,
    "Spor" to Icons.Filled.SportsSoccer,
    "Çocuk" to Icons.Filled.ChildCare
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            XStreamTheme {
                XStreamApp()
            }
        }
    }
}

@Composable
private fun XStreamTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = XStreamColors.blue,
            secondary = XStreamColors.sky,
            background = XStreamColors.background,
            surface = XStreamColors.surface,
            onPrimary = Color.White,
            onBackground = XStreamColors.white,
            onSurface = XStreamColors.white
        ),
        content = content
    )
}

@Composable
private fun XStreamApp() {
    val screenWidth = LocalConfiguration.current.screenWidthDp
    val compact = screenWidth < 620
    val expanded = screenWidth >= 900

    var selectedSection by rememberSaveable { mutableStateOf("Ana Sayfa") }
    var selectedCategory by rememberSaveable { mutableStateOf("Tümü") }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var searchText by rememberSaveable { mutableStateOf("") }
    var selectedItem by remember { mutableStateOf<DemoItem?>(null) }
    var showProfileInfo by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = XStreamColors.background,
        bottomBar = {
            if (compact) {
                CompactNavigation(
                    selected = selectedSection,
                    onSelect = { selectedSection = it }
                )
            }
        }
    ) { contentPadding ->
        Row(
            modifier = Modifier
                .fillMaxSize()
                .background(XStreamColors.background)
                .padding(contentPadding)
        ) {
            if (!compact) {
                SideNavigation(
                    selected = selectedSection,
                    expanded = expanded,
                    onSelect = { selectedSection = it }
                )
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            ) {
                TopBar(
                    title = selectedSection,
                    searchOpen = searchOpen,
                    searchText = searchText,
                    onSearchToggle = {
                        searchOpen = !searchOpen
                        if (!searchOpen) searchText = ""
                    },
                    onSearchChange = { searchText = it },
                    onProfileClick = { showProfileInfo = true },
                    compact = compact
                )

                when {
                    selectedSection == "Ayarlar" -> SettingsPreview()
                    selectedSection == "M3U Listeleri" -> M3uPreview()
                    searchText.isNotBlank() -> SearchPreview(
                        query = searchText,
                        onItemClick = { selectedItem = it }
                    )
                    selectedSection == "Ana Sayfa" -> HomeFeed(
                        compact = compact,
                        selectedCategory = selectedCategory,
                        onCategorySelect = { selectedCategory = it },
                        onItemClick = { selectedItem = it },
                        onLiveClick = { selectedSection = "Canlı TV" }
                    )
                    else -> DestinationFeed(
                        section = selectedSection,
                        compact = compact,
                        onItemClick = { selectedItem = it }
                    )
                }
            }
        }
    }

    selectedItem?.let { item ->
        AlertDialog(
            onDismissRequest = { selectedItem = null },
            containerColor = XStreamColors.surfaceAlt,
            title = { Text(item.title, color = XStreamColors.white, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "Bu ekranda örnek içerik gösteriliyor. Xtream profilleri, M3U kaynakları ve gerçek yayın oynatımı sonraki geliştirme aşamasında bağlanacak.",
                    color = XStreamColors.muted
                )
            },
            confirmButton = {
                Button(
                    onClick = { selectedItem = null },
                    colors = ButtonDefaults.buttonColors(containerColor = XStreamColors.blue)
                ) {
                    Text("Tamam")
                }
            }
        )
    }

    if (showProfileInfo) {
        AlertDialog(
            onDismissRequest = { showProfileInfo = false },
            containerColor = XStreamColors.surfaceAlt,
            title = { Text("Profil 1", color = XStreamColors.white) },
            text = {
                Text(
                    "Bu başlangıç sürümünde profil alanı tasarım örneğidir. Xtream Codes giriş ve profil eşitleme henüz bağlanmadı.",
                    color = XStreamColors.muted
                )
            },
            confirmButton = {
                Button(
                    onClick = { showProfileInfo = false },
                    colors = ButtonDefaults.buttonColors(containerColor = XStreamColors.blue)
                ) {
                    Text("Kapat")
                }
            }
        )
    }
}

@Composable
private fun SideNavigation(
    selected: String,
    expanded: Boolean,
    onSelect: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .width(if (expanded) 218.dp else 82.dp)
            .fillMaxHeight()
            .background(XStreamColors.sidebar)
            .padding(horizontal = if (expanded) 12.dp else 8.dp, vertical = 18.dp),
        horizontalAlignment = if (expanded) Alignment.Start else Alignment.CenterHorizontally
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                imageVector = Icons.Filled.LiveTv,
                contentDescription = null,
                tint = XStreamColors.blue,
                modifier = Modifier.size(42.dp)
            )
            if (expanded) {
                Text(
                    "XStream",
                    color = XStreamColors.white,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.ExtraBold
                )
                Text(
                    "IPTV",
                    color = XStreamColors.sky,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Spacer(Modifier.height(24.dp))

        destinations.forEach { destination ->
            SideNavigationItem(
                destination = destination,
                selected = selected == destination.title,
                expanded = expanded,
                onClick = { onSelect(destination.title) }
            )
            Spacer(Modifier.height(6.dp))
        }

        Spacer(Modifier.weight(1f))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(XStreamColors.surface)
                .border(1.dp, XStreamColors.stroke, RoundedCornerShape(14.dp))
                .padding(vertical = 12.dp, horizontal = if (expanded) 10.dp else 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(Icons.Filled.AccountCircle, contentDescription = null, tint = XStreamColors.blue)
            if (expanded) {
                Spacer(Modifier.width(8.dp))
                Column {
                    Text("Profil 1", color = XStreamColors.white, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Text("Bağlantı bekleniyor", color = XStreamColors.muted, fontSize = 10.sp)
                }
            }
        }
    }
}

@Composable
private fun SideNavigationItem(
    destination: Destination,
    selected: Boolean,
    expanded: Boolean,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(13.dp)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .clip(shape)
            .background(
                if (selected) XStreamColors.blue.copy(alpha = 0.96f)
                else if (focused) XStreamColors.surfaceAlt
                else Color.Transparent
            )
            .border(
                width = if (focused) 3.dp else if (selected) 1.dp else 0.dp,
                color = if (focused) Color.White else XStreamColors.blue,
                shape = shape
            )
            .clickable(onClick = onClick)
            .padding(horizontal = if (expanded) 12.dp else 0.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (expanded) Arrangement.Start else Arrangement.Center
    ) {
        Icon(
            destination.icon,
            contentDescription = destination.title,
            tint = if (selected || focused) Color.White else XStreamColors.muted,
            modifier = Modifier.size(21.dp)
        )
        if (expanded) {
            Spacer(Modifier.width(12.dp))
            Text(
                destination.title,
                color = if (selected || focused) Color.White else XStreamColors.white,
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun CompactNavigation(
    selected: String,
    onSelect: (String) -> Unit
) {
    val items = listOf(
        destinations[0],
        destinations[1],
        destinations[4],
        destinations[6]
    )
    NavigationBar(
        containerColor = XStreamColors.sidebar,
        contentColor = XStreamColors.white
    ) {
        items.forEach { item ->
            NavigationBarItem(
                selected = selected == item.title,
                onClick = { onSelect(item.title) },
                icon = { Icon(item.icon, contentDescription = item.title) },
                label = { Text(item.title, fontSize = 10.sp, maxLines = 1) },
                alwaysShowLabel = true,
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = Color.White,
                    selectedTextColor = XStreamColors.sky,
                    indicatorColor = XStreamColors.blue,
                    unselectedIconColor = XStreamColors.muted,
                    unselectedTextColor = XStreamColors.muted
                )
            )
        }
    }
}

@Composable
private fun TopBar(
    title: String,
    searchOpen: Boolean,
    searchText: String,
    onSearchToggle: () -> Unit,
    onSearchChange: (String) -> Unit,
    onProfileClick: () -> Unit,
    compact: Boolean
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(XStreamColors.background)
            .padding(horizontal = if (compact) 16.dp else 26.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (!searchOpen) {
            Text(
                title,
                color = XStreamColors.white,
                fontSize = if (compact) 20.sp else 24.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )
        } else {
            TextField(
                value = searchText,
                onValueChange = onSearchChange,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                singleLine = true,
                placeholder = { Text("Kanal, film veya dizi ara", color = XStreamColors.muted) },
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = XStreamColors.surface,
                    unfocusedContainerColor = XStreamColors.surface,
                    focusedTextColor = XStreamColors.white,
                    unfocusedTextColor = XStreamColors.white,
                    cursorColor = XStreamColors.sky,
                    focusedIndicatorColor = XStreamColors.blue,
                    unfocusedIndicatorColor = XStreamColors.stroke
                )
            )
        }

        IconButton(onClick = onSearchToggle) {
            Icon(
                Icons.Filled.Search,
                contentDescription = "Ara",
                tint = if (searchOpen) XStreamColors.sky else XStreamColors.white
            )
        }

        if (!compact) {
            IconButton(onClick = onProfileClick) {
                Icon(Icons.Filled.AccountCircle, contentDescription = "Profil", tint = XStreamColors.sky)
            }
        }
    }
}

@Composable
private fun HomeFeed(
    compact: Boolean,
    selectedCategory: String,
    onCategorySelect: (String) -> Unit,
    onItemClick: (DemoItem) -> Unit,
    onLiveClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = if (compact) 16.dp else 26.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        HeroBanner(compact = compact, onLiveClick = onLiveClick)

        CategoryPicker(
            selected = selectedCategory,
            onSelect = onCategorySelect
        )

        when (selectedCategory) {
            "Canlı TV" -> PosterSection("Canlı Yayındaki Kanallar", liveSamples, compact, onItemClick)
            "Filmler" -> PosterSection("Öne Çıkan Filmler", movieSamples, compact, onItemClick)
            "Diziler" -> PosterSection("Popüler Diziler", seriesSamples, compact, onItemClick)
            "Spor" -> PosterSection("Spor Kanalları", liveSamples.take(3), compact, onItemClick)
            "Çocuk" -> PosterSection("Çocuk İçerikleri", seriesSamples.take(2), compact, onItemClick)
            else -> {
                PosterSection("Şu Anda Canlı", liveSamples, compact, onItemClick)
                PosterSection("Öne Çıkan Filmler", movieSamples, compact, onItemClick)
                PosterSection("Popüler Diziler", seriesSamples, compact, onItemClick)
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun HeroBanner(
    compact: Boolean,
    onLiveClick: () -> Unit
) {
    val shape = RoundedCornerShape(24.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(if (compact) 220.dp else 250.dp)
            .clip(shape)
            .background(
                Brush.horizontalGradient(
                    listOf(Color(0xFF10213B), Color(0xFF123D67), Color(0xFF071629))
                )
            )
            .border(1.dp, Color(0xFF244C79), shape)
            .padding(if (compact) 20.dp else 30.dp)
    ) {
        Canvas(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .size(if (compact) 150.dp else 250.dp)
        ) {
            drawCircle(
                color = XStreamColors.sky.copy(alpha = 0.15f),
                radius = size.minDimension * 0.48f,
                style = Stroke(width = 3.dp.toPx())
            )
            drawCircle(
                color = XStreamColors.blue.copy(alpha = 0.26f),
                radius = size.minDimension * 0.31f,
                style = Stroke(width = 7.dp.toPx())
            )
            drawCircle(
                color = XStreamColors.sky.copy(alpha = 0.12f),
                radius = size.minDimension * 0.12f
            )
        }

        Column(
            modifier = Modifier
                .fillMaxHeight()
                .widthIn(max = if (compact) 280.dp else 480.dp),
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                "XSTREAM IPTV",
                color = XStreamColors.sky,
                fontSize = if (compact) 13.sp else 15.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 2.sp
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "Eğlence dünyası tek ekranda",
                color = XStreamColors.white,
                fontSize = if (compact) 23.sp else 34.sp,
                fontWeight = FontWeight.ExtraBold,
                lineHeight = if (compact) 28.sp else 40.sp
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "Canlı yayınlarını, filmlerini ve dizilerini keşfet.",
                color = XStreamColors.muted,
                fontSize = if (compact) 12.sp else 15.sp,
                maxLines = 2
            )
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = onLiveClick,
                colors = ButtonDefaults.buttonColors(
                    containerColor = XStreamColors.blue,
                    contentColor = Color.White
                )
            ) {
                Icon(Icons.Filled.PlayArrow, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("Canlı TV'yi Aç", fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun CategoryPicker(
    selected: String,
    onSelect: (String) -> Unit
) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        items(categoryFilters) { (label, icon) ->
            var focused by remember { mutableStateOf(false) }
            val active = selected == label
            val shape = RoundedCornerShape(14.dp)
            Row(
                modifier = Modifier
                    .height(48.dp)
                    .onFocusChanged { focused = it.isFocused }
                    .focusable()
                    .clip(shape)
                    .background(
                        if (active) XStreamColors.blue
                        else if (focused) XStreamColors.surfaceAlt
                        else XStreamColors.surface
                    )
                    .border(
                        if (focused) 3.dp else 1.dp,
                        if (focused) Color.White else XStreamColors.stroke,
                        shape
                    )
                    .clickable { onSelect(label) }
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(icon, contentDescription = null, tint = if (active || focused) Color.White else XStreamColors.sky)
                Spacer(Modifier.width(8.dp))
                Text(
                    label,
                    color = XStreamColors.white,
                    fontSize = 13.sp,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                )
            }
        }
    }
}

@Composable
private fun PosterSection(
    title: String,
    entries: List<DemoItem>,
    compact: Boolean,
    onItemClick: (DemoItem) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .width(4.dp)
                    .height(24.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(XStreamColors.blue)
            )
            Spacer(Modifier.width(10.dp))
            Text(
                title,
                color = XStreamColors.white,
                fontSize = if (compact) 17.sp else 20.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )
            Text(
                "Tümünü Gör",
                color = XStreamColors.sky,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
            Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = XStreamColors.sky)
        }

        LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            items(entries) { entry ->
                PosterCard(entry, compact, onClick = { onItemClick(entry) })
            }
        }
    }
}

@Composable
private fun PosterCard(
    item: DemoItem,
    compact: Boolean,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(16.dp)

    Box(
        modifier = Modifier
            .width(if (compact) 128.dp else 158.dp)
            .height(if (compact) 176.dp else 214.dp)
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .clickable(onClick = onClick)
            .clip(shape)
            .background(Brush.linearGradient(item.colors))
            .border(
                if (focused) 3.dp else 1.dp,
                if (focused) Color.White else XStreamColors.stroke,
                shape
            )
            .padding(12.dp)
    ) {
        Text(
            item.badge,
            color = Color.White,
            fontSize = 9.sp,
            fontWeight = FontWeight.ExtraBold,
            modifier = Modifier
                .align(Alignment.TopStart)
                .clip(RoundedCornerShape(6.dp))
                .background(XStreamColors.blue.copy(alpha = 0.9f))
                .padding(horizontal = 7.dp, vertical = 4.dp)
        )

        Icon(
            item.icon,
            contentDescription = null,
            tint = Color.White.copy(alpha = 0.48f),
            modifier = Modifier
                .align(Alignment.Center)
                .size(if (compact) 42.dp else 54.dp)
        )

        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
        ) {
            Text(
                item.title,
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                item.subtitle,
                color = Color.White.copy(alpha = 0.76f),
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun DestinationFeed(
    section: String,
    compact: Boolean,
    onItemClick: (DemoItem) -> Unit
) {
    val entries = when (section) {
        "Canlı TV" -> liveSamples
        "Filmler" -> movieSamples
        "Diziler" -> seriesSamples
        "Favorilerim" -> movieSamples.take(2) + liveSamples.take(2)
        else -> liveSamples
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = if (compact) 16.dp else 26.dp, vertical = 22.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        Text(
            section,
            color = XStreamColors.white,
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            "İçeriklerini kolayca keşfet ve kumandayla rahatça gezin.",
            color = XStreamColors.muted,
            fontSize = 13.sp
        )
        PosterSection(section + " • Öne Çıkanlar", entries, compact, onItemClick)
    }
}

@Composable
private fun SearchPreview(
    query: String,
    onItemClick: (DemoItem) -> Unit
) {
    val all = liveSamples + movieSamples + seriesSamples
    val matches = all.filter {
        it.title.contains(query, ignoreCase = true) ||
            it.subtitle.contains(query, ignoreCase = true)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        Text("Arama sonuçları", color = XStreamColors.white, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        if (matches.isEmpty()) {
            Text("Örnek içeriklerde sonuç bulunamadı.", color = XStreamColors.muted)
        } else {
            PosterSection("Bulunan içerikler", matches, false, onItemClick)
        }
    }
}

@Composable
private fun M3uPreview() {
    InfoPanel(
        icon = Icons.Filled.PlaylistPlay,
        title = "M3U listelerin burada olacak",
        description = "M3U URL ekleme, dosyadan içe aktarma, liste yenileme ve listeye özel kanal grupları bu ekranda yer alacak."
    )
}

@Composable
private fun SettingsPreview() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("Ayarlar", color = XStreamColors.white, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        InfoTile("Görünüm", "Koyu tema ve ekran düzeni")
        InfoTile("Oynatıcı", "Varsayılan oynatıcı ve yayın tercihleri")
        InfoTile("Eşitleme", "Telefon ve Android TV arasında güvenli eşitleme")
        InfoTile("Hakkında", "XStream IPTV uygulama bilgileri")
    }
}

@Composable
private fun InfoPanel(
    icon: ImageVector,
    title: String,
    description: String
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(XStreamColors.surface)
                .border(1.dp, XStreamColors.stroke, RoundedCornerShape(22.dp))
                .padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Icon(icon, contentDescription = null, tint = XStreamColors.sky, modifier = Modifier.size(48.dp))
            Text(title, color = XStreamColors.white, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text(description, color = XStreamColors.muted, fontSize = 13.sp)
        }
    }
}

@Composable
private fun InfoTile(title: String, description: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(XStreamColors.surface)
            .border(1.dp, XStreamColors.stroke, RoundedCornerShape(16.dp))
            .padding(18.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Filled.Star, contentDescription = null, tint = XStreamColors.sky)
        Spacer(Modifier.width(14.dp))
        Column {
            Text(title, color = XStreamColors.white, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(description, color = XStreamColors.muted, fontSize = 12.sp)
        }
    }
}
