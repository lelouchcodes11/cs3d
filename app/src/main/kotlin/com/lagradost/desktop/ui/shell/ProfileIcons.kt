package com.lagradost.desktop.ui.shell

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import org.jetbrains.skia.Image
import java.util.concurrent.ConcurrentHashMap

data class ProfileIcon(val id: String, val name: String, val category: String)

object ProfileIconLoader {
    internal const val MAX_CACHED_ICONS = 32
    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, ImageBitmap>(MAX_CACHED_ICONS + 8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?) = size > MAX_CACHED_ICONS
    }
    private val missing = ConcurrentHashMap.newKeySet<String>()
    private val inFlight = ConcurrentHashMap<String, Deferred<ImageBitmap?>>()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val ioDispatcher = Dispatchers.IO.limitedParallelism(4)
    private val loadScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    @Volatile
    internal var onDecodeForTest: ((String) -> Unit)? = null

    fun cached(id: String): ImageBitmap? = synchronized(cacheLock) { cache[id] }

    internal fun cachedCount(): Int = synchronized(cacheLock) { cache.size }

    internal fun isMissing(id: String): Boolean = id in missing

    fun load(id: String): ImageBitmap? {
        cached(id)?.let { return it }
        if (id in missing) return null
        return decodeAndCache(id)
    }

    suspend fun loadAsync(id: String): ImageBitmap? {
        cached(id)?.let { return it }
        if (id in missing) return null
        val deferred = inFlight.computeIfAbsent(id) {
            loadScope.async(start = CoroutineStart.LAZY) {
                decodeAndCache(id)
            }.also { d ->
                d.invokeOnCompletion { inFlight.remove(id, d) }
            }
        }
        deferred.start()
        return deferred.await()
    }

    private fun decodeAndCache(id: String): ImageBitmap? {
        cached(id)?.let { return it }
        if (id in missing) return null
        onDecodeForTest?.invoke(id)
        val bmp = runCatching {
            val stream = ProfileIconLoader::class.java.classLoader.getResourceAsStream("profile_icons/$id.webp")
                ?: return@runCatching null
            val bytes = stream.use { it.readBytes() }
            Image.makeFromEncoded(bytes).use { it.toComposeImageBitmap() }
        }.getOrNull()
        if (bmp != null) {
            synchronized(cacheLock) { cache[id] = bmp }
        } else {
            missing.add(id)
        }
        return bmp
    }

    /** Releases cached native Skia profile icon bitmaps when minimized or entering video playback. */
    fun clearCache() {
        synchronized(cacheLock) { cache.clear() }
    }

    internal fun clearCacheForTest() {
        synchronized(cacheLock) { cache.clear() }
        missing.clear()
        inFlight.clear()
    }
}

object ProfileIconCatalog {
    val all: List<ProfileIcon> = listOf(
        ProfileIcon("the_classics_scarlet_chilleez", "Scarlet Chilleez", "The Classics"),
        ProfileIcon("the_classics_sunny_chilleez", "Sunny Chilleez", "The Classics"),
        ProfileIcon("the_classics_robin_chilleez", "Robin Chilleez", "The Classics"),
        ProfileIcon("the_classics_dusty_chilleez", "Dusty Chilleez", "The Classics"),
        ProfileIcon("the_classics_purple_superhero", "Purple Superhero", "The Classics"),
        ProfileIcon("the_classics_moustache", "Moustache", "The Classics"),
        ProfileIcon("the_classics_dog", "Dog", "The Classics"),
        ProfileIcon("the_classics_red_superhero", "Red Superhero", "The Classics"),
        ProfileIcon("the_classics_purple_penguin", "Purple Penguin", "The Classics"),
        ProfileIcon("the_classics_pink_giggle", "Pink Giggle", "The Classics"),
        ProfileIcon("the_classics_chicken", "Chicken", "The Classics"),
        ProfileIcon("the_classics_eyepatch", "Eyepatch", "The Classics"),
        ProfileIcon("the_classics_alien", "Alien", "The Classics"),
        ProfileIcon("the_classics_robot", "Robot", "The Classics"),
        ProfileIcon("the_classics_mummy", "Mummy", "The Classics"),
        ProfileIcon("the_classics_helmet", "Helmet", "The Classics"),
        ProfileIcon("the_classics_red_smile", "Red Smile", "The Classics"),
        ProfileIcon("the_classics_dark_grey_smile", "Dark Grey Smile", "The Classics"),
        ProfileIcon("the_classics_yellow_smile", "Yellow Smile", "The Classics"),
        ProfileIcon("the_classics_green_smile", "Green Smile", "The Classics"),
        ProfileIcon("the_classics_purple_smile", "Purple Smile", "The Classics"),
        ProfileIcon("the_classics_pink_smile", "Pink Smile", "The Classics"),
        ProfileIcon("stranger_things_eleven", "ELEVEN", "Stranger Things"),
        ProfileIcon("stranger_things_mike", "MIKE", "Stranger Things"),
        ProfileIcon("stranger_things_will", "WILL", "Stranger Things"),
        ProfileIcon("stranger_things_lucas", "LUCAS", "Stranger Things"),
        ProfileIcon("stranger_things_max", "MAX", "Stranger Things"),
        ProfileIcon("stranger_things_dustin", "DUSTIN", "Stranger Things"),
        ProfileIcon("stranger_things_steve", "STEVE", "Stranger Things"),
        ProfileIcon("stranger_things_nancy", "NANCY", "Stranger Things"),
        ProfileIcon("stranger_things_jonathan", "JONATHAN", "Stranger Things"),
        ProfileIcon("stranger_things_robin", "ROBIN", "Stranger Things"),
        ProfileIcon("stranger_things_hopper", "HOPPER", "Stranger Things"),
        ProfileIcon("stranger_things_joyce", "JOYCE", "Stranger Things"),
        ProfileIcon("stranger_things_holly", "HOLLY", "Stranger Things"),
        ProfileIcon("stranger_things_derek", "DEREK", "Stranger Things"),
        ProfileIcon("stranger_things_erica", "ERICA", "Stranger Things"),
        ProfileIcon("stranger_things_henry", "HENRY", "Stranger Things"),
        ProfileIcon("stranger_things_murray", "MURRAY", "Stranger Things"),
        ProfileIcon("stranger_things_karen", "KAREN", "Stranger Things"),
        ProfileIcon("stranger_things_dr_kay", "Dr KAY", "Stranger Things"),
        ProfileIcon("stranger_things_demogorgon", "DEMOGORGON", "Stranger Things"),
        ProfileIcon("stranger_things_vecna", "VECNA", "Stranger Things"),
        ProfileIcon("money_heist_mask", "Mask", "Money Heist"),
        ProfileIcon("money_heist_professor", "Professor", "Money Heist"),
        ProfileIcon("money_heist_tokio", "Tokio", "Money Heist"),
        ProfileIcon("money_heist_nairobi", "Nairobi", "Money Heist"),
        ProfileIcon("money_heist_sierra", "Sierra", "Money Heist"),
        ProfileIcon("money_heist_rio", "Rio", "Money Heist"),
        ProfileIcon("money_heist_denver", "Denver", "Money Heist"),
        ProfileIcon("money_heist_lisboa", "Lisboa", "Money Heist"),
        ProfileIcon("money_heist_berlin", "Berlin", "Money Heist"),
        ProfileIcon("money_heist_palermo", "Palermo", "Money Heist"),
        ProfileIcon("one_piece_luffy", "Luffy", "ONE PIECE"),
        ProfileIcon("one_piece_nami", "Nami", "ONE PIECE"),
        ProfileIcon("one_piece_zoro", "Zoro", "ONE PIECE"),
        ProfileIcon("one_piece_usopp", "Usopp", "ONE PIECE"),
        ProfileIcon("one_piece_sanji", "Sanji", "ONE PIECE"),
        ProfileIcon("one_piece_miss_wednesday", "Miss Wednesday", "ONE PIECE"),
        ProfileIcon("one_piece_chopper", "Chopper", "ONE PIECE"),
        ProfileIcon("one_piece_miss_all_sunday", "Miss All Sunday", "ONE PIECE"),
        ProfileIcon("one_piece_going_merry", "Going Merry", "ONE PIECE"),
        ProfileIcon("one_piece_straw_hats_jolly_roger", "Straw Hats Jolly Roger", "ONE PIECE"),
        ProfileIcon("one_piece_jolly_roger", "Jolly Roger", "ONE PIECE"),
        ProfileIcon("one_piece_shanks", "Shanks", "ONE PIECE"),
        ProfileIcon("one_piece_garp", "Garp", "ONE PIECE"),
        ProfileIcon("one_piece_koby", "Koby", "ONE PIECE"),
        ProfileIcon("one_piece_mihawk", "Mihawk", "ONE PIECE"),
        ProfileIcon("one_piece_arlong", "Arlong", "ONE PIECE"),
        ProfileIcon("one_piece_buggy", "Buggy", "ONE PIECE"),
        ProfileIcon("one_piece_den_den_mushi", "Den Den Mushi", "ONE PIECE"),
        ProfileIcon("wednesday_1", "Wednesday #1", "Wednesday"),
        ProfileIcon("wednesday_2", "Wednesday #2", "Wednesday"),
        ProfileIcon("wednesday_3", "Wednesday #3", "Wednesday"),
        ProfileIcon("wednesday_4", "Wednesday #4", "Wednesday"),
        ProfileIcon("wednesday_5", "Wednesday #5", "Wednesday"),
        ProfileIcon("wednesday_6", "Wednesday #6", "Wednesday"),
        ProfileIcon("wednesday_7", "Wednesday #7", "Wednesday"),
        ProfileIcon("wednesday_8", "Wednesday #8", "Wednesday"),
        ProfileIcon("wednesday_9", "Wednesday #9", "Wednesday"),
        ProfileIcon("wednesday_10", "Wednesday #10", "Wednesday"),
        ProfileIcon("wednesday_11", "Wednesday #11", "Wednesday"),
        ProfileIcon("wednesday_12", "Wednesday #12", "Wednesday"),
        ProfileIcon("wednesday_13", "Wednesday #13", "Wednesday"),
        ProfileIcon("avatar_the_last_airbender_aang", "Aang", "Avatar: The Last Airbender"),
        ProfileIcon("avatar_the_last_airbender_avatar_aang", "Avatar Aang", "Avatar: The Last Airbender"),
        ProfileIcon("avatar_the_last_airbender_toph", "Toph", "Avatar: The Last Airbender"),
        ProfileIcon("avatar_the_last_airbender_katara", "Katara", "Avatar: The Last Airbender"),
        ProfileIcon("avatar_the_last_airbender_zuko", "Zuko", "Avatar: The Last Airbender"),
        ProfileIcon("avatar_the_last_airbender_sokka", "Sokka", "Avatar: The Last Airbender"),
        ProfileIcon("avatar_the_last_airbender_appa", "Appa", "Avatar: The Last Airbender"),
        ProfileIcon("avatar_the_last_airbender_ozai", "Ozai", "Avatar: The Last Airbender"),
        ProfileIcon("avatar_the_last_airbender_momo", "Momo", "Avatar: The Last Airbender"),
        ProfileIcon("avatar_the_last_airbender_iroh", "Iroh", "Avatar: The Last Airbender"),
        ProfileIcon("avatar_the_last_airbender_suki", "Suki", "Avatar: The Last Airbender"),
        ProfileIcon("avatar_the_last_airbender_azula", "Azula", "Avatar: The Last Airbender"),
        ProfileIcon("squid_game_front_man", "Front Man", "Squid Game"),
        ProfileIcon("squid_game_masked_manager", "Masked Manager", "Squid Game"),
        ProfileIcon("squid_game_masked_soldier", "Masked Soldier", "Squid Game"),
        ProfileIcon("squid_game_masked_worker", "Masked Worker", "Squid Game"),
        ProfileIcon("squid_game_masked_officer", "Masked Officer", "Squid Game"),
        ProfileIcon("squid_game_young_hee", "Young-hee", "Squid Game"),
        ProfileIcon("squid_game_7", "Squid Game #7", "Squid Game"),
        ProfileIcon("squid_game_gi_hun", "Gi-hun", "Squid Game"),
        ProfileIcon("squid_game_gi_hun_season_2", "Gi-hun Season 2", "Squid Game"),
        ProfileIcon("squid_game_in_ho", "In-ho", "Squid Game"),
        ProfileIcon("squid_game_myung_gi", "Myung-gi", "Squid Game"),
        ProfileIcon("squid_game_hyun_ju", "Hyun-ju", "Squid Game"),
        ProfileIcon("squid_game_thanos", "Thanos", "Squid Game"),
        ProfileIcon("squid_game_jun_hee", "Jun-hee", "Squid Game"),
        ProfileIcon("squid_game_jun_ho", "Jun-ho", "Squid Game"),
        ProfileIcon("squid_game_recruiter", "Recruiter", "Squid Game"),
        ProfileIcon("squid_game_no_eul", "No-eul", "Squid Game"),
        ProfileIcon("squid_game_piggy_bank", "Piggy Bank", "Squid Game"),
        ProfileIcon("squid_game_dalgona", "Dalgona", "Squid Game"),
        ProfileIcon("squid_game_20", "Squid Game #20", "Squid Game"),
        ProfileIcon("lucifer_lucifer", "Lucifer", "Lucifer"),
        ProfileIcon("lucifer_chloe", "Chloe", "Lucifer"),
        ProfileIcon("lucifer_maze", "Maze", "Lucifer"),
        ProfileIcon("lucifer_amenadiel", "Amenadiel", "Lucifer"),
        ProfileIcon("lucifer_linda", "Linda", "Lucifer"),
        ProfileIcon("lucifer_dan", "Dan", "Lucifer"),
        ProfileIcon("lucifer_ella", "Ella", "Lucifer"),
        ProfileIcon("lucifer_8", "Lucifer #8", "Lucifer"),
        ProfileIcon("alice_in_borderland_1", "Alice in Borderland #1", "Alice in Borderland"),
        ProfileIcon("alice_in_borderland_2", "Alice in Borderland #2", "Alice in Borderland"),
        ProfileIcon("alice_in_borderland_3", "Alice in Borderland #3", "Alice in Borderland"),
        ProfileIcon("alice_in_borderland_4", "Alice in Borderland #4", "Alice in Borderland"),
        ProfileIcon("alice_in_borderland_5", "Alice in Borderland #5", "Alice in Borderland"),
        ProfileIcon("alice_in_borderland_6", "Alice in Borderland #6", "Alice in Borderland"),
        ProfileIcon("alice_in_borderland_7", "Alice in Borderland #7", "Alice in Borderland"),
        ProfileIcon("alice_in_borderland_8", "Alice in Borderland #8", "Alice in Borderland"),
        ProfileIcon("alice_in_borderland_9", "Alice in Borderland #9", "Alice in Borderland"),
        ProfileIcon("alice_in_borderland_10", "Alice in Borderland #10", "Alice in Borderland"),
        ProfileIcon("alice_in_borderland_11", "Alice in Borderland #11", "Alice in Borderland"),
        ProfileIcon("alice_in_borderland_12", "Alice in Borderland #12", "Alice in Borderland"),
        ProfileIcon("cobra_kai_johnny", "Johnny", "Cobra Kai"),
        ProfileIcon("cobra_kai_daniel", "Daniel", "Cobra Kai"),
        ProfileIcon("cobra_kai_miguel", "Miguel", "Cobra Kai"),
        ProfileIcon("cobra_kai_robbie", "Robbie", "Cobra Kai"),
        ProfileIcon("cobra_kai_tory", "Tory", "Cobra Kai"),
        ProfileIcon("cobra_kai_samantha", "Samantha", "Cobra Kai"),
        ProfileIcon("cobra_kai_hawk", "Hawk", "Cobra Kai"),
        ProfileIcon("cobra_kai_kenny", "Kenny", "Cobra Kai"),
        ProfileIcon("cobra_kai_demetri", "Demetri", "Cobra Kai"),
        ProfileIcon("cobra_kai_chozen", "Chozen", "Cobra Kai"),
        ProfileIcon("cobra_kai_kreese", "Kreese", "Cobra Kai"),
        ProfileIcon("cobra_kai_mr_miyagi", "Mr. Miyagi", "Cobra Kai"),
        ProfileIcon("cobra_kai_terry_silver", "Terry Silver", "Cobra Kai"),
        ProfileIcon("cobra_kai_sensei_kim", "Sensei Kim", "Cobra Kai"),
        ProfileIcon("cobra_kai_sensei_wolf", "Sensei Wolf", "Cobra Kai"),
        ProfileIcon("cobra_kai_kwon", "Kwon", "Cobra Kai"),
        ProfileIcon("cobra_kai_zara", "Zara", "Cobra Kai"),
        ProfileIcon("cobra_kai_anthony", "Anthony", "Cobra Kai"),
        ProfileIcon("cobra_kai_devon", "Devon", "Cobra Kai"),
        ProfileIcon("cobra_kai_axel", "Axel", "Cobra Kai"),
        ProfileIcon("cobra_kai_carmen", "Carmen", "Cobra Kai"),
        ProfileIcon("cobra_kai_amanda", "Amanda", "Cobra Kai"),
        ProfileIcon("raw_roman", "ROMAN", "Raw"),
        ProfileIcon("raw_cody", "CODY", "Raw"),
        ProfileIcon("raw_rhea", "RHEA", "Raw"),
        ProfileIcon("raw_oba", "OBA", "Raw"),
        ProfileIcon("raw_penta", "PENTA", "Raw"),
        ProfileIcon("raw_stephanie", "STEPHANIE", "Raw"),
        ProfileIcon("raw_cm_punk", "CM PUNK", "Raw"),
        ProfileIcon("raw_liv", "LIV", "Raw"),
        ProfileIcon("raw_john_cena", "JOHN CENA", "Raw"),
        ProfileIcon("raw_rey", "REY", "Raw"),
        ProfileIcon("minnal_murali_minnal", "Minnal", "Minnal Murali"),
        ProfileIcon("minnal_murali_shibu", "Shibu", "Minnal Murali"),
        ProfileIcon("minnal_murali_bijji", "Bijji", "Minnal Murali"),
        ProfileIcon("minnal_murali_josemon", "Josemon", "Minnal Murali"),
        ProfileIcon("minnal_murali_minnal_bird", "Minnal Bird", "Minnal Murali"),
        ProfileIcon("minnal_murali_shibu_masked", "Shibu Masked", "Minnal Murali"),
        ProfileIcon("bridgerton_sophie_baek", "Sophie Baek", "Bridgerton"),
        ProfileIcon("bridgerton_benedict_bridgerton", "Benedict Bridgerton", "Bridgerton"),
        ProfileIcon("bridgerton_penelope_featherington", "Penelope Featherington", "Bridgerton"),
        ProfileIcon("bridgerton_colin_bridgerton", "Colin Bridgerton", "Bridgerton"),
        ProfileIcon("bridgerton_kate_sharma", "Kate Sharma", "Bridgerton"),
        ProfileIcon("bridgerton_anthony_bridgerton", "Anthony Bridgerton", "Bridgerton"),
        ProfileIcon("bridgerton_eloise_bridgerton", "Eloise Bridgerton", "Bridgerton"),
        ProfileIcon("bridgerton_francesca_bridgerton", "Francesca Bridgerton", "Bridgerton"),
        ProfileIcon("bridgerton_lady_bridgerton", "Lady Bridgerton", "Bridgerton"),
        ProfileIcon("bridgerton_queen_charlotte", "Queen Charlotte", "Bridgerton"),
        ProfileIcon("bridgerton_lady_danbury", "Lady Danbury", "Bridgerton"),
        ProfileIcon("bridgerton_daphne_bridgerton", "Daphne Bridgerton", "Bridgerton"),
        ProfileIcon("bridgerton_simon_basset", "Simon Basset", "Bridgerton"),
        ProfileIcon("bridgerton_lady_featherington", "Lady Featherington", "Bridgerton"),
        ProfileIcon("bridgerton_edwina_sharma", "Edwina Sharma", "Bridgerton"),
        ProfileIcon("bridgerton_lady_whistledown", "Lady Whistledown", "Bridgerton"),
        ProfileIcon("lost_in_space_john", "John", "Lost in Space"),
        ProfileIcon("lost_in_space_maureen", "Maureen", "Lost in Space"),
        ProfileIcon("lost_in_space_judy", "Judy", "Lost in Space"),
        ProfileIcon("lost_in_space_penny", "Penny", "Lost in Space"),
        ProfileIcon("lost_in_space_will", "Will", "Lost in Space"),
        ProfileIcon("lost_in_space_don_west", "Don West", "Lost in Space"),
        ProfileIcon("lost_in_space_dr_smith", "Dr. Smith", "Lost in Space"),
        ProfileIcon("lost_in_space_robot", "Robot", "Lost in Space"),
        ProfileIcon("lost_in_space_chicken_lis", "Chicken LIS", "Lost in Space"),
        ProfileIcon("dark_young_jonas", "Young Jonas", "Dark"),
        ProfileIcon("dark_young_marta", "Young Marta", "Dark"),
        ProfileIcon("dark_old_jonas", "Old Jonas", "Dark"),
        ProfileIcon("dark_old_marta", "Old Marta", "Dark"),
        ProfileIcon("dark_noah", "Noah", "Dark"),
        ProfileIcon("dark_claudia", "Claudia", "Dark"),
        ProfileIcon("dark_mikkel", "Mikkel", "Dark"),
        ProfileIcon("dark_tannhaus", "Tannhaus", "Dark"),
        ProfileIcon("dark_trinity_knot", "Trinity Knot", "Dark"),
        ProfileIcon("dark_time_machine", "Time Machine", "Dark"),
        ProfileIcon("dark_dark_matter", "Dark Matter", "Dark"),
        ProfileIcon("lupin_assane_the_gentleman_thief", "Assane the gentleman thief", "Lupin"),
        ProfileIcon("lupin_assane_the_sapeur", "Assane the Sapeur", "Lupin"),
        ProfileIcon("lupin_assane_the_trash_collector", "Assane the Trash Collector", "Lupin"),
        ProfileIcon("lupin_assane_the_suave_man", "Assane the Suave Man", "Lupin"),
        ProfileIcon("lupin_assane_the_security_guard", "Assane the Security Guard", "Lupin"),
        ProfileIcon("lupin_assane_the_hat", "Assane the Hat", "Lupin"),
        ProfileIcon("lupin_the_black_pearl", "The Black Pearl", "Lupin"),
        ProfileIcon("lupin_assane_the_gangster", "Assane the Gangster", "Lupin"),
        ProfileIcon("lupin_assane_the_geek", "Assane the geek", "Lupin"),
        ProfileIcon("lupin_assane_the_businessman", "Assane the businessman", "Lupin"),
        ProfileIcon("lupin_assane_the_janitor", "Assane the janitor", "Lupin"),
        ProfileIcon("lupin_j_accuse", "J’accuse", "Lupin"),
        ProfileIcon("lupin_assane_the_old_man", "Assane the old man", "Lupin"),
        ProfileIcon("stranger_things_tales_from_85_eleven", "Eleven", "Stranger Things: Tales From '85"),
        ProfileIcon("stranger_things_tales_from_85_mike", "Mike", "Stranger Things: Tales From '85"),
        ProfileIcon("stranger_things_tales_from_85_dustin", "Dustin", "Stranger Things: Tales From '85"),
        ProfileIcon("stranger_things_tales_from_85_will", "Will", "Stranger Things: Tales From '85"),
        ProfileIcon("stranger_things_tales_from_85_lucas", "Lucas", "Stranger Things: Tales From '85"),
        ProfileIcon("stranger_things_tales_from_85_max", "Max", "Stranger Things: Tales From '85"),
        ProfileIcon("stranger_things_tales_from_85_nikki", "Nikki", "Stranger Things: Tales From '85"),
        ProfileIcon("kpop_demon_hunters_rumi", "Rumi", "KPop Demon Hunters"),
        ProfileIcon("kpop_demon_hunters_mira", "Mira", "KPop Demon Hunters"),
        ProfileIcon("kpop_demon_hunters_zoey", "Zoey", "KPop Demon Hunters"),
        ProfileIcon("kpop_demon_hunters_jinu", "Jinu", "KPop Demon Hunters"),
        ProfileIcon("kpop_demon_hunters_abby_saja", "Abby Saja", "KPop Demon Hunters"),
        ProfileIcon("kpop_demon_hunters_mystery_saja", "Mystery Saja", "KPop Demon Hunters"),
        ProfileIcon("kpop_demon_hunters_baby_saja", "Baby Saja", "KPop Demon Hunters"),
        ProfileIcon("kpop_demon_hunters_romance_saja", "Romance Saja", "KPop Demon Hunters"),
        ProfileIcon("kpop_demon_hunters_bobby", "Bobby", "KPop Demon Hunters"),
        ProfileIcon("kpop_demon_hunters_sussie", "Sussie", "KPop Demon Hunters"),
        ProfileIcon("kpop_demon_hunters_derpy", "Derpy", "KPop Demon Hunters"),
        ProfileIcon("outer_banks_john_b", "John B", "Outer Banks"),
        ProfileIcon("outer_banks_sarah", "Sarah", "Outer Banks"),
        ProfileIcon("outer_banks_jj", "JJ", "Outer Banks"),
        ProfileIcon("outer_banks_kiara", "Kiara", "Outer Banks"),
        ProfileIcon("outer_banks_pope", "Pope", "Outer Banks"),
        ProfileIcon("outer_banks_cleo", "Cleo", "Outer Banks"),
        ProfileIcon("outer_banks_rafe", "Rafe", "Outer Banks"),
        ProfileIcon("the_witcher_geralt", "Geralt", "The Witcher"),
        ProfileIcon("the_witcher_ciri", "Ciri", "The Witcher"),
        ProfileIcon("the_witcher_yennefer", "Yennefer", "The Witcher"),
        ProfileIcon("the_witcher_jaskier", "Jaskier", "The Witcher"),
        ProfileIcon("the_witcher_roach", "Roach", "The Witcher"),
        ProfileIcon("the_witcher_grondo", "Grondo", "The Witcher"),
        ProfileIcon("the_witcher_wraith", "Wraith", "The Witcher"),
        ProfileIcon("the_witcher_wolf_medallion", "Wolf Medallion", "The Witcher"),
        ProfileIcon("jurassic_world_chaos_theory_allosaurus", "Allosaurus", "Jurassic World: Chaos Theory"),
        ProfileIcon("jurassic_world_chaos_theory_ghost", "Ghost", "Jurassic World: Chaos Theory"),
        ProfileIcon("jurassic_world_chaos_theory_bumpy", "Bumpy", "Jurassic World: Chaos Theory"),
        ProfileIcon("jurassic_world_chaos_theory_atrociraptor", "Atrociraptor", "Jurassic World: Chaos Theory"),
        ProfileIcon("jurassic_world_chaos_theory_nasu", "Nasu", "Jurassic World: Chaos Theory"),
        ProfileIcon("jurassic_world_chaos_theory_trex", "Trex", "Jurassic World: Chaos Theory"),
        ProfileIcon("jurassic_world_chaos_theory_darius", "Darius", "Jurassic World: Chaos Theory"),
        ProfileIcon("jurassic_world_chaos_theory_ben", "Ben", "Jurassic World: Chaos Theory"),
        ProfileIcon("jurassic_world_chaos_theory_kenji", "Kenji", "Jurassic World: Chaos Theory"),
        ProfileIcon("jurassic_world_chaos_theory_sammy", "Sammy", "Jurassic World: Chaos Theory"),
        ProfileIcon("jurassic_world_chaos_theory_yaz", "Yaz", "Jurassic World: Chaos Theory"),
        ProfileIcon("jurassic_world_chaos_theory_brooklynn", "Brooklynn", "Jurassic World: Chaos Theory"),
        ProfileIcon("sex_education_otis", "Otis", "Sex Education"),
        ProfileIcon("sex_education_maeve", "Maeve", "Sex Education"),
        ProfileIcon("sex_education_jean", "Jean", "Sex Education"),
        ProfileIcon("sex_education_eric", "Eric", "Sex Education"),
        ProfileIcon("sex_education_aimee", "Aimee", "Sex Education"),
        ProfileIcon("sex_education_adam", "Adam", "Sex Education"),
        ProfileIcon("sex_education_jackson", "Jackson", "Sex Education"),
        ProfileIcon("sex_education_ola", "Ola", "Sex Education"),
        ProfileIcon("sex_education_lily", "Lily", "Sex Education"),
        ProfileIcon("sex_education_viv", "Viv", "Sex Education"),
        ProfileIcon("sex_education_isaac", "Isaac", "Sex Education"),
        ProfileIcon("sex_education_ruby", "Ruby", "Sex Education"),
        ProfileIcon("sex_education_rahim", "Rahim", "Sex Education"),
        ProfileIcon("sex_education_cal", "Cal", "Sex Education"),
        ProfileIcon("sex_education_anwar", "Anwar", "Sex Education"),
        ProfileIcon("sex_education_olivia", "Olivia", "Sex Education"),
        ProfileIcon("sonic_prime_sonic", "Sonic", "Sonic Prime"),
        ProfileIcon("sonic_prime_tails", "Tails", "Sonic Prime"),
        ProfileIcon("sonic_prime_amy_rose", "Amy Rose", "Sonic Prime"),
        ProfileIcon("sonic_prime_dr_eggman", "Dr. Eggman", "Sonic Prime"),
        ProfileIcon("sonic_prime_knuckles", "Knuckles", "Sonic Prime"),
        ProfileIcon("sonic_prime_shadow", "Shadow", "Sonic Prime"),
        ProfileIcon("sonic_prime_rouge", "Rouge", "Sonic Prime"),
        ProfileIcon("sonic_prime_big_the_cat_froggy", "Big the Cat & Froggy", "Sonic Prime"),
        ProfileIcon("sonic_prime_tails_nine", "Tails Nine", "Sonic Prime"),
        ProfileIcon("sonic_prime_rusty_rose", "Rusty Rose", "Sonic Prime"),
        ProfileIcon("sonic_prime_renegade_knuckles", "Renegade Knuckles", "Sonic Prime"),
        ProfileIcon("sonic_prime_mr_dr_eggman", "Mr. Dr. Eggman", "Sonic Prime"),
        ProfileIcon("sonic_prime_rebel_rouge", "Rebel Rouge", "Sonic Prime"),
        ProfileIcon("sonic_prime_knuckles_the_dread", "Knuckles the Dread", "Sonic Prime"),
        ProfileIcon("sonic_prime_mangey_tails", "Mangey Tails", "Sonic Prime"),
        ProfileIcon("sonic_prime_thorn_rose", "Thorn Rose", "Sonic Prime"),
        ProfileIcon("sonic_prime_black_rose", "Black Rose", "Sonic Prime"),
        ProfileIcon("sonic_prime_dr_babble", "Dr. Babble", "Sonic Prime"),
        ProfileIcon("sonic_prime_dr_don_t", "Dr. Don't", "Sonic Prime"),
        ProfileIcon("sonic_prime_dr_deep", "Dr. Deep", "Sonic Prime"),
        ProfileIcon("sonic_prime_dr_done_it", "Dr. Done It", "Sonic Prime"),
        ProfileIcon("the_gentlemen_eddie_horniman", "Eddie Horniman", "The Gentlemen"),
        ProfileIcon("the_gentlemen_susie_glass", "Susie Glass", "The Gentlemen"),
        ProfileIcon("the_gentlemen_geoff", "Geoff", "The Gentlemen"),
        ProfileIcon("the_gentlemen_bobby_glass", "Bobby Glass", "The Gentlemen"),
        ProfileIcon("the_gentlemen_jack_glass", "Jack Glass", "The Gentlemen"),
        ProfileIcon("the_gentlemen_lady_sabrina", "Lady Sabrina", "The Gentlemen"),
        ProfileIcon("the_gentlemen_jimmy", "Jimmy", "The Gentlemen"),
        ProfileIcon("the_gentlemen_stanley_johnston", "Stanley Johnston", "The Gentlemen"),
        ProfileIcon("the_gentlemen_freddie_horniman", "Freddie Horniman", "The Gentlemen"),
        ProfileIcon("the_gentlemen_charlotte_horniman", "Charlotte Horniman", "The Gentlemen"),
        ProfileIcon("trollhunters_tales_of_arcadia_jim", "Jim", "Trollhunters: Tales of Arcadia"),
        ProfileIcon("trollhunters_tales_of_arcadia_claire", "Claire", "Trollhunters: Tales of Arcadia"),
        ProfileIcon("trollhunters_tales_of_arcadia_toby", "Toby", "Trollhunters: Tales of Arcadia"),
        ProfileIcon("trollhunters_tales_of_arcadia_blinky", "Blinky", "Trollhunters: Tales of Arcadia"),
        ProfileIcon("trollhunters_tales_of_arcadia_aaarrrgghh", "AAARRRGGHH!!!", "Trollhunters: Tales of Arcadia"),
        ProfileIcon("trollhunters_tales_of_arcadia_draal", "Draal", "Trollhunters: Tales of Arcadia"),
        ProfileIcon("trollhunters_tales_of_arcadia_gnome_chompsky", "Gnome Chompsky", "Trollhunters: Tales of Arcadia"),
        ProfileIcon("trollhunters_tales_of_arcadia_amulet", "Amulet", "Trollhunters: Tales of Arcadia"),
        ProfileIcon("the_crown_corgi", "Corgi", "The Crown"),
        ProfileIcon("the_crown_queen_elizabeth_claire_foy", "Queen Elizabeth - Claire Foy", "The Crown"),
        ProfileIcon("the_crown_queen_elizabeth_olivia_coleman", "Queen Elizabeth - Olivia Coleman", "The Crown"),
        ProfileIcon("the_crown_queen_elizabeth_imelda_staunton", "Queen Elizabeth - Imelda Staunton", "The Crown"),
        ProfileIcon("the_crown_prince_charles_josh_o_connor", "Prince Charles - Josh O'Connor", "The Crown"),
        ProfileIcon("the_crown_prince_charles_dominic_west", "Prince Charles - Dominic West", "The Crown"),
        ProfileIcon("the_crown_lady_diana", "Lady Diana", "The Crown"),
        ProfileIcon("the_crown_princess_diana", "Princess Diana", "The Crown"),
        ProfileIcon("the_crown_prince_phillip_matt_smith", "Prince Phillip - Matt Smith", "The Crown"),
        ProfileIcon("the_crown_prince_phillip_tobias_menzies", "Prince Phillip - Tobias Menzies", "The Crown"),
        ProfileIcon("the_crown_prince_philip_jonathan_pryce", "Prince Philip - Jonathan Pryce", "The Crown"),
        ProfileIcon("the_crown_princess_margaret_vanessa_kirby", "Princess Margaret - Vanessa Kirby", "The Crown"),
        ProfileIcon("the_crown_princess_margaret_helena_bonham_carter", "Princess Margaret - Helena Bonham Carter", "The Crown"),
        ProfileIcon("the_crown_princess_margaret_lesley_manville", "Princess Margaret - Lesley Manville", "The Crown"),
        ProfileIcon("the_sea_beast_maisie", "Maisie", "The Sea Beast"),
        ProfileIcon("the_sea_beast_jacob", "Jacob", "The Sea Beast"),
        ProfileIcon("the_sea_beast_blue", "Blue", "The Sea Beast"),
        ProfileIcon("the_sea_beast_red", "Red", "The Sea Beast"),
        ProfileIcon("the_sea_beast_captain_crow", "Captain Crow", "The Sea Beast"),
        ProfileIcon("the_sea_beast_sarah", "Sarah", "The Sea Beast"),
        ProfileIcon("spy_kids_armageddon_tony", "Tony", "Spy Kids: Armageddon"),
        ProfileIcon("spy_kids_armageddon_terrence", "Terrence", "Spy Kids: Armageddon"),
        ProfileIcon("spy_kids_armageddon_heck", "Heck", "Spy Kids: Armageddon"),
        ProfileIcon("spy_kids_armageddon_bronson", "Bronson", "Spy Kids: Armageddon"),
        ProfileIcon("arcane_jinx", "Jinx", "Arcane"),
        ProfileIcon("arcane_vi", "Vi", "Arcane"),
        ProfileIcon("arcane_caitlyn", "Caitlyn", "Arcane"),
        ProfileIcon("arcane_ekko", "Ekko", "Arcane"),
        ProfileIcon("arcane_viktor", "Viktor", "Arcane"),
        ProfileIcon("arcane_mel", "Mel", "Arcane"),
        ProfileIcon("arcane_poro", "Poro", "Arcane"),
        ProfileIcon("arcane_jayce", "Jayce", "Arcane"),
        ProfileIcon("arcane_heimerdinger", "Heimerdinger", "Arcane"),
        ProfileIcon("arcane_sevika", "Sevika", "Arcane"),
        ProfileIcon("arcane_silco", "Silco", "Arcane"),
        ProfileIcon("arcane_vander", "Vander", "Arcane"),
    )

    private val byId: Map<String, ProfileIcon> by lazy { all.associateBy { it.id } }

    val categories: List<String> = all.map { it.category }.distinct()

    fun find(id: String): ProfileIcon? = byId[id]

    val coolDefaults: List<ProfileIcon> by lazy {
        // a profile that has not chosen a picture gets one of The Classics (the first profile Scarlet Chilleez, the next ones the others in turn)
        listOf(
            "the_classics_scarlet_chilleez",
            "the_classics_purple_penguin",
            "the_classics_alien",
            "the_classics_robot",
            "the_classics_sunny_chilleez",
            "the_classics_pink_giggle",
            "the_classics_red_superhero",
            "the_classics_dog",
            "the_classics_chicken",
            "the_classics_moustache",
        ).mapNotNull { find(it) }
    }

    fun defaultFor(keyIndex: Int): ProfileIcon {
        val list = coolDefaults
        if (list.isEmpty()) return all.first()
        val idx = Math.floorMod(keyIndex, list.size)
        return list[idx]
    }
}
