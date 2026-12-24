package one.meshcore.map

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import one.meshcore.backup.RegionSelection
import one.meshcore.chat.translation.platformPreferredLanguage
import one.meshcore.core.resources.R

@Composable
fun regionDisplayName(region: RegionSelection): String =
    RegionalAreas.displayName(region, platformPreferredLanguage(), subdivisionNameMap())

@Composable
fun countryDisplayName(code: String): String = RegionalAreas.countryDisplayName(code, platformPreferredLanguage())

@Composable
fun subdivisionDisplayName(code: String): String =
    RegionalAreas.subdivisionDisplayName(code, subdivisionNameMap()) ?: code

@Composable
private fun subdivisionNameMap(): Map<String, String> = mapOf(
    "US-AL" to stringResource(R.string.settings_region_subdivision_us_al),
    "US-AK" to stringResource(R.string.settings_region_subdivision_us_ak),
    "US-AZ" to stringResource(R.string.settings_region_subdivision_us_az),
    "US-AR" to stringResource(R.string.settings_region_subdivision_us_ar),
    "US-CA" to stringResource(R.string.settings_region_subdivision_us_ca),
    "US-CO" to stringResource(R.string.settings_region_subdivision_us_co),
    "US-CT" to stringResource(R.string.settings_region_subdivision_us_ct),
    "US-DE" to stringResource(R.string.settings_region_subdivision_us_de),
    "US-DC" to stringResource(R.string.settings_region_subdivision_us_dc),
    "US-FL" to stringResource(R.string.settings_region_subdivision_us_fl),
    "US-GA" to stringResource(R.string.settings_region_subdivision_us_ga),
    "US-HI" to stringResource(R.string.settings_region_subdivision_us_hi),
    "US-ID" to stringResource(R.string.settings_region_subdivision_us_id),
    "US-IL" to stringResource(R.string.settings_region_subdivision_us_il),
    "US-IN" to stringResource(R.string.settings_region_subdivision_us_in),
    "US-IA" to stringResource(R.string.settings_region_subdivision_us_ia),
    "US-KS" to stringResource(R.string.settings_region_subdivision_us_ks),
    "US-KY" to stringResource(R.string.settings_region_subdivision_us_ky),
    "US-LA" to stringResource(R.string.settings_region_subdivision_us_la),
    "US-ME" to stringResource(R.string.settings_region_subdivision_us_me),
    "US-MD" to stringResource(R.string.settings_region_subdivision_us_md),
    "US-MA" to stringResource(R.string.settings_region_subdivision_us_ma),
    "US-MI" to stringResource(R.string.settings_region_subdivision_us_mi),
    "US-MN" to stringResource(R.string.settings_region_subdivision_us_mn),
    "US-MS" to stringResource(R.string.settings_region_subdivision_us_ms),
    "US-MO" to stringResource(R.string.settings_region_subdivision_us_mo),
    "US-MT" to stringResource(R.string.settings_region_subdivision_us_mt),
    "US-NE" to stringResource(R.string.settings_region_subdivision_us_ne),
    "US-NV" to stringResource(R.string.settings_region_subdivision_us_nv),
    "US-NH" to stringResource(R.string.settings_region_subdivision_us_nh),
    "US-NJ" to stringResource(R.string.settings_region_subdivision_us_nj),
    "US-NM" to stringResource(R.string.settings_region_subdivision_us_nm),
    "US-NY" to stringResource(R.string.settings_region_subdivision_us_ny),
    "US-NC" to stringResource(R.string.settings_region_subdivision_us_nc),
    "US-ND" to stringResource(R.string.settings_region_subdivision_us_nd),
    "US-OH" to stringResource(R.string.settings_region_subdivision_us_oh),
    "US-OK" to stringResource(R.string.settings_region_subdivision_us_ok),
    "US-OR" to stringResource(R.string.settings_region_subdivision_us_or),
    "US-PA" to stringResource(R.string.settings_region_subdivision_us_pa),
    "US-RI" to stringResource(R.string.settings_region_subdivision_us_ri),
    "US-SC" to stringResource(R.string.settings_region_subdivision_us_sc),
    "US-SD" to stringResource(R.string.settings_region_subdivision_us_sd),
    "US-TN" to stringResource(R.string.settings_region_subdivision_us_tn),
    "US-TX" to stringResource(R.string.settings_region_subdivision_us_tx),
    "US-UT" to stringResource(R.string.settings_region_subdivision_us_ut),
    "US-VT" to stringResource(R.string.settings_region_subdivision_us_vt),
    "US-VA" to stringResource(R.string.settings_region_subdivision_us_va),
    "US-WA" to stringResource(R.string.settings_region_subdivision_us_wa),
    "US-WV" to stringResource(R.string.settings_region_subdivision_us_wv),
    "US-WI" to stringResource(R.string.settings_region_subdivision_us_wi),
    "US-WY" to stringResource(R.string.settings_region_subdivision_us_wy),
    "AU-ACT" to stringResource(R.string.settings_region_subdivision_au_act),
    "AU-NSW" to stringResource(R.string.settings_region_subdivision_au_nsw),
    "AU-NT" to stringResource(R.string.settings_region_subdivision_au_nt),
    "AU-QLD" to stringResource(R.string.settings_region_subdivision_au_qld),
    "AU-SA" to stringResource(R.string.settings_region_subdivision_au_sa),
    "AU-TAS" to stringResource(R.string.settings_region_subdivision_au_tas),
    "AU-VIC" to stringResource(R.string.settings_region_subdivision_au_vic),
    "AU-WA" to stringResource(R.string.settings_region_subdivision_au_wa),
    "CA-AB" to stringResource(R.string.settings_region_subdivision_ca_ab),
    "CA-BC" to stringResource(R.string.settings_region_subdivision_ca_bc),
    "CA-MB" to stringResource(R.string.settings_region_subdivision_ca_mb),
    "CA-NB" to stringResource(R.string.settings_region_subdivision_ca_nb),
    "CA-NL" to stringResource(R.string.settings_region_subdivision_ca_nl),
    "CA-NS" to stringResource(R.string.settings_region_subdivision_ca_ns),
    "CA-NT" to stringResource(R.string.settings_region_subdivision_ca_nt),
    "CA-NU" to stringResource(R.string.settings_region_subdivision_ca_nu),
    "CA-ON" to stringResource(R.string.settings_region_subdivision_ca_on),
    "CA-PE" to stringResource(R.string.settings_region_subdivision_ca_pe),
    "CA-QC" to stringResource(R.string.settings_region_subdivision_ca_qc),
    "CA-SK" to stringResource(R.string.settings_region_subdivision_ca_sk),
    "CA-YT" to stringResource(R.string.settings_region_subdivision_ca_yt),
)
