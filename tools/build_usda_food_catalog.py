#!/usr/bin/env python3
"""Build the bundled Public Domain (CC0 1.0) USDA FoodData Central offline catalog.

Downloads (or reads from --cache-dir) the official USDA FoodData Central bulk CSV releases:
  1. Survey Foods (FNDDS 2021-2023, 2024-10-31): real "as-consumed" everyday English meals & cafe drinks
  2. Foundation Foods (2026-04-30): laboratory-analyzed whole foods with full micronutrient coverage
  3. SR Legacy Foods (2018-04): comprehensive whole & basic foods with 39-nutrient profiles

Outputs the exact 48-column TSV schema consumed by SwiftCore's `FoodCatalogImporter`
(`noop-android/Packages/StrandCore/Sources/StrandCore/Resources/food-usda.tsv` + `food-usda.json`).

Licence: Public Domain (CC0 1.0 Universal) — U.S. Department of Agriculture, Agricultural Research Service.
Stdlib only; zero third-party Python dependencies.
"""

from __future__ import annotations

import argparse
import csv
import hashlib
import io
import json
import os
import re
import sys
import urllib.request
import zipfile
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Tuple

TABLE_FORMAT = 1

DATASETS = {
    "survey": {
        "label": "USDA FNDDS Survey Foods (2021-2023)",
        "release": "2024-10-31",
        "filename": "survey.zip",
        "url": "https://fdc.nal.usda.gov/fdc-datasets/FoodData_Central_survey_food_csv_2024-10-31.zip",
        "data_type": "survey_fndds_food",
    },
    "foundation": {
        "label": "USDA Foundation Foods",
        "release": "2026-04-30",
        "filename": "foundation.zip",
        "url": "https://fdc.nal.usda.gov/fdc-datasets/FoodData_Central_foundation_food_csv_2026-04-30.zip",
        "data_type": "foundation_food",
    },
    "sr_legacy": {
        "label": "USDA SR Legacy Foods",
        "release": "2018-04",
        "filename": "sr_legacy.zip",
        "url": "https://fdc.nal.usda.gov/fdc-datasets/FoodData_Central_sr_legacy_food_csv_2018-04.zip",
        "data_type": "sr_legacy_food",
    },
}

META_COLUMNS = [
    "id",
    "source",
    "name",
    "name_en",
    "brand",
    "group",
    "nova",
    "serving_g",
    "serving_label",
]

# Exact order of `FoodNutrient.allCases` in StrandCore/Food/FoodNutrient.swift (39 nutrients).
NUTRIENT_COLUMNS = [
    "energy_kcal",
    "protein_g",
    "carbs_g",
    "fat_g",
    "fiber_g",
    "sugar_g",
    "sat_fat_g",
    "mono_fat_g",
    "poly_fat_g",
    "omega3_g",
    "epa_g",
    "dha_g",
    "alcohol_g",
    "water_g",
    "cholesterol_mg",
    "sodium_mg",
    "salt_g",
    "potassium_mg",
    "calcium_mg",
    "magnesium_mg",
    "phosphorus_mg",
    "iron_mg",
    "zinc_mg",
    "iodine_ug",
    "copper_mg",
    "manganese_mg",
    "vitamin_a_ug",
    "vitamin_d_ug",
    "vitamin_e_mg",
    "vitamin_k_ug",
    "thiamin_mg",
    "riboflavin_mg",
    "niacin_mg",
    "vitamin_b6_mg",
    "folate_ug",
    "vitamin_b12_ug",
    "vitamin_c_mg",
    "pantothenic_mg",
    "biotin_ug",
]

# Direct USDA canonical nutrient_nbr -> StrandCore column name.
# Keying by `nutrient_nbr` works identically across Survey FNDDS (whose food_nutrient.csv stores
# nutrient_nbr in `nutrient_id`) AND SR Legacy / Foundation (whose food_nutrient.csv stores nutrient.id).
DIRECT_NUTRIENT_NBRS: Dict[str, str] = {
    "208": "energy_kcal",
    "203": "protein_g",
    "205": "carbs_g",
    "204": "fat_g",
    "291": "fiber_g",
    "269": "sugar_g",
    "606": "sat_fat_g",
    "645": "mono_fat_g",
    "646": "poly_fat_g",
    "629": "epa_g",
    "621": "dha_g",
    "221": "alcohol_g",
    "255": "water_g",
    "601": "cholesterol_mg",
    "307": "sodium_mg",
    "306": "potassium_mg",
    "301": "calcium_mg",
    "304": "magnesium_mg",
    "305": "phosphorus_mg",
    "303": "iron_mg",
    "309": "zinc_mg",
    "314": "iodine_ug",
    "312": "copper_mg",
    "315": "manganese_mg",
    "320": "vitamin_a_ug",
    "328": "vitamin_d_ug",
    "323": "vitamin_e_mg",
    "430": "vitamin_k_ug",
    "404": "thiamin_mg",
    "405": "riboflavin_mg",
    "406": "niacin_mg",
    "415": "vitamin_b6_mg",
    "417": "folate_ug",
    "418": "vitamin_b12_ug",
    "401": "vitamin_c_mg",
    "410": "pantothenic_mg",
    "416": "biotin_ug",
}

# Fallback / auxiliary USDA nutrient numbers needed for derived fields.
AUX_NUTRIENT_NBRS = {
    "957",    # Energy (Atwater General Factors) kcal
    "958",    # Energy (Atwater Specific Factors) kcal
    "268",    # Energy kJ
    "269.3",  # Sugars, Total (Foundation)
    "324",    # Vitamin D IU
    "851",    # PUFA 18:3 n-3 (ALA)
    "619",    # PUFA 18:3 (fallback when 851 absent)
    "631",    # PUFA 22:5 n-3 (DPA)
}

WANTED_NUTRIENT_NBRS = set(DIRECT_NUTRIENT_NBRS.keys()) | AUX_NUTRIENT_NBRS

# Map SR Legacy / Foundation `food_category_id` -> BLS-compatible single-letter group code
# so `FoodGroupMotif` & `FoodScore` classify USDA foods identically to BLS.
SR_CATEGORY_TO_GROUP: Dict[str, str] = {
    "1": "M",   # Dairy and Egg Products (eggs overridden to E by name check)
    "2": "G",   # Spices and Herbs
    "4": "Q",   # Fats and Oils
    "5": "V",   # Poultry Products
    "6": "X",   # Soups, Sauces, and Gravies
    "7": "W",   # Sausages and Luncheon Meats
    "8": "C",   # Breakfast Cereals
    "9": "F",   # Fruits and Fruit Juices
    "10": "U",  # Pork Products
    "11": "G",  # Vegetables and Vegetable Products
    "12": "H",  # Nut and Seed Products
    "13": "U",  # Beef Products
    "14": "N",  # Beverages
    "15": "T",  # Finfish and Shellfish Products
    "16": "H",  # Legumes and Legume Products
    "17": "U",  # Lamb, Veal, and Game Products
    "18": "B",  # Baked Products
    "19": "S",  # Sweets
    "20": "C",  # Cereal Grains and Pasta
    "21": "X",  # Fast Foods
    "22": "X",  # Meals, Entrees, and Side Dishes
    "23": "S",  # Snacks
    "25": "X",  # Restaurant Foods
    "28": "P",  # Alcoholic Beverages
}

SR_EXCLUDED_CATEGORIES = {"3", "24", "26", "27"}  # Baby Foods, Native/Alaska, Branded, QC

# Chain / branded / institutional noise patterns excluded from SR Legacy to keep search crisp & lean.
SR_BRAND_NOISE_RE = re.compile(
    r"\b("
    r"kfc|popeyes|cracker barrel|mcdonald|burger king|wendy'?s|taco bell|domino'?s|"
    r"pizza hut|little caesars|papa john|chick-fil-a|arby'?s|carl'?s jr|jack in the box|"
    r"subway|applebee|olive garden|denny'?s|t\.g\.i\.|friday'?s|carrabba|red lobster|"
    r"outback|panera|panda express|chobani|pillsbury|kraft|kellogg|general mills|campbell|"
    r"hormel|oscar mayer|nabisco|keebler|pepperidge farm|george weston|quaker|post|"
    r"stouffer|hot pockets|lean pockets|morningstar|boca|gerber|enfamil|similac|"
    r"pediasure|ensure|slimfast|boost|glucerna|usda commodity|school lunch|babyfood|"
    r"infant formula|toddler|formulated bar|powerbar|clif bar|zoneperfect|met-rx|"
    r"archway|entemann|hostess|little debbie|tastykake|mission foods|ortega|old el paso|"
    r"pace|prego|ragu|hunts|heinz|french'?s|hellmann|best foods|miracle whip|"
    r"dannon|yoplait|breyers|haagen|ben & jerry|sara lee|thomas english|nature valley|"
    r"kashi|cascadian|bear naked|special k|cheerios|frosted flakes|froot loops|"
    r"rice krispies|corn flakes|raisin bran|lucky charms|cocoa puffs|reese'?s|hershey|"
    r"mars|snickers|m&m|milky way|twix|kit kat|oreo|chips ahoy|ritz|triscuit|wheat thins|"
    r"doritos|cheetos|fritos|lay'?s|ruffles|pringles|tostitos|goldfish|cheez-it|"
    r"coca-cola|pepsi|sprite|fanta|mountain dew|dr pepper|gatorade|powerade|red bull|"
    r"monster energy|rockstar|starbucks|dunkin|dannon|silk|almond breeze|so delicious|"
    r"v8|ocean spray|tropicana|minute maid|welch'?s|mott'?s|smucker|jif|skippy|peter pan|"
    r"planters|blue diamond|wonderful|land o lakes|sargento|tilamook|tillamook|"
    r"philadelphia|velveeta|cheez whiz|breakstone|knudsen|daisy|cabot|kerrygold|"
    r"tyson|perdue|foster farms|jennie-o|butterball|jimmy dean|johnsonville|hillshire|"
    r"smithfield|spam|armour|libby|bumble bee|starkist|chicken of the sea|gorton|"
    r"mrs\. paul|van de kamp|birds eye|green giant|ore-ida|mccain|alexia|del monte|"
    r"dole|chiquita|sun-maid|sunsweet|progresso|healthy choice|lean cuisine|smart ones|"
    r"marie callender|banquet|swanson|hungry-man|michelina|amy'?s|annie'?s|di giornio|"
    r"digiorno|tombstone|red baron|totino|bagel bites|eggo|aunt jemima|bisquick|"
    r"betty crocker|duncan hines|jell-o|cool whip|reddi-wip|coffee-mate|international delight|"
    r"nesquik|ovaltine|swiss miss|tang|kool-aid|crystal light|lipton|snapple|arizona|"
    r"fast foods|restaurant,|vending|military|mre|alaska native|navajo|hopi|apache|shoshone|sioux|kiowa"
    r")\b",
    re.IGNORECASE,
)

# Exclude infant/baby FNDDS categories (WWEIA codes >= 9000 except 9802/9999, plus explicit baby/formula names).
FNDDS_EXCLUDED_RE = re.compile(
    r"\b(baby food|babyfood|infant formula|human milk|milk, human|toddler|nutrition powder|"
    r"pediasure|ensure|boost|glucerna|slimfast|enteral|meal replacement, liquid)\b",
    re.IGNORECASE,
)


@dataclass
class UsdaFood:
    fdc_id: int
    dataset: str  # "foundation" | "survey" | "sr_legacy"
    raw_name: str
    clean_name: str
    group: str
    serving_g: Optional[float] = None
    serving_label: Optional[str] = None
    nutrients: Dict[str, float] = field(default_factory=dict)


def wweia_to_group(cat_code: str, name: str) -> str:
    low = name.lower()
    if any(k in low for k in ("egg", "omelet", "frittata", "quiche")):
        return "E"
    try:
        c = int(cat_code)
    except ValueError:
        c = 0
    if 1000 <= c < 2000:
        return "M"  # Milk, dairy, yogurt, cheese
    if 2000 <= c < 2200:
        return "U"  # Beef, pork, lamb
    if 2200 <= c < 2400:
        return "V"  # Chicken, turkey, poultry
    if 2400 <= c < 2500:
        return "T"  # Fish & seafood
    if 2500 <= c < 2600:
        return "E"  # Eggs
    if 2600 <= c < 2700:
        return "W"  # Cured meats / sausages
    if 2800 <= c < 2900:
        return "H"  # Beans, peas, legumes, nuts, seeds
    if 3000 <= c < 4000:
        return "X"  # Mixed dishes, sandwiches, pizza, soups
    if 4000 <= c < 4200:
        return "C"  # Rice, pasta, grains
    if 4200 <= c < 4600:
        return "B"  # Breads, rolls, tortillas
    if 4600 <= c < 5000:
        return "C"  # Oats, cereals
    if 5000 <= c < 6000:
        return "S"  # Snacks & sweets
    if 6000 <= c < 6200:
        return "F"  # Fruits
    if 6800 <= c < 7000 or ("potato" in low and "sweet" not in low):
        return "K"  # White potatoes (excluded from AHEI vegetables)
    if 6400 <= c < 6800:
        return "G"  # Vegetables
    if 7000 <= c < 7500:
        return "N"  # Non-alcoholic beverages, coffee, tea, juice
    if 7500 <= c < 7600:
        return "P"  # Alcoholic beverages
    if 8000 <= c < 9000:
        return "Q"  # Fats, oils, dressings, condiments
    return "X"


def sr_category_to_group(cat_id: str, name: str) -> str:
    low = name.lower()
    if cat_id == "1" and any(k in low for k in ("egg", "omelet")):
        return "E"
    if cat_id == "11" and "potato" in low and "sweet" not in low:
        return "K"
    return SR_CATEGORY_TO_GROUP.get(cat_id, "X")


def clean_description(raw: str, dataset: str) -> str:
    s = raw.strip()
    if dataset == "survey":
        # Tidy FNDDS dietary-survey jargon while keeping natural English meaning.
        s = re.sub(r",?\s*\bNFS\b", "", s)
        s = re.sub(r",?\s*\bNS as to [^,;]+", "", s)
        s = re.sub(r",?\s*\bfrom (?:fresh|frozen|canned|raw)\b", lambda m: m.group(0), s)
        s = re.sub(r"\s{2,}", " ", s).strip(" ,")
    else:
        # Tidy USDA SR Legacy / Foundation boilerplate parentheses.
        s = re.sub(r"\s*\(Includes foods for USDA'?s Food Distribution Program\)", "", s, flags=re.IGNORECASE)
        s = re.sub(r",?\s*with added vitamin [A-Za-z0-9 and,]+$", "", s, flags=re.IGNORECASE)
        s = re.sub(r",?\s*unenriched\b", "", s, flags=re.IGNORECASE)
        s = re.sub(r",?\s*enriched\b", "", s, flags=re.IGNORECASE)
        s = re.sub(r"\s{2,}", " ", s).strip(" ,")
    # Replace USDA inch-mark quotes (`0" fat`, `1/4" fat`, `1/8" fat`) & non-breaking spaces.
    s = s.replace("\u00a0", " ")
    s = re.sub(r'(\d)"', r"\1 in", s)
    s = s.replace('"', "")
    # Remove any double commas or trailing punctuation artifacts.
    s = re.sub(r",\s*,+", ",", s)
    s = re.sub(r"\s+,", ",", s)
    s = s.replace("\t", " ").replace("\r", " ").replace("\n", " ").strip(" ,")
    return s


def norm_key(name: str) -> str:
    return re.sub(r"[^a-z0-9]+", " ", name.lower()).strip()


def fmt_num(val: float) -> str:
    if val == 0:
        return "0"
    if abs(val) >= 100:
        s = f"{val:.1f}"
    elif abs(val) >= 10:
        s = f"{val:.2f}"
    elif abs(val) >= 1:
        s = f"{val:.3f}"
    else:
        s = f"{val:.4f}"
    if "." in s:
        s = s.rstrip("0").rstrip(".")
    return "0" if s == "-0" else s


def pick_best_portion(
    portions: List[Tuple[int, str, float]],
) -> Tuple[Optional[float], Optional[str]]:
    """Choose the most intuitive everyday household portion (avoiding 'Quantity not specified' & '100 g')."""
    best: Optional[Tuple[int, float, str]] = None
    for seq, label, grams in portions:
        if not grams or grams <= 0 or grams > 2500:
            continue
        clean_label = re.sub(r"\s+", " ", label.strip()).replace("\t", " ")
        low = clean_label.lower()
        if not clean_label or "quantity not specified" in low or "guideline amount" in low:
            continue
        if low in ("100 g", "100g", "1 g", "1g", "1 oz", "1 fl oz", "1 cubic inch"):
            continue
        # Rank everyday household units highest.
        priority = 50
        if any(k in low for k in ("1 medium", "1 large", "1 slice", "1 cup", "1 serving", "1 egg", "1 fillet", "1 breast", "1 bowl", "1 piece", "1 sandwich", "1 burger", "1 mug", "1 glass", "1 bottle", "1 can", "1 container", "1 tbsp", "1 tablespoon")):
            priority = 10
        elif any(k in low for k in ("medium", "large", "small", "slice", "cup", "serving", "piece", "bar", "pat", "link", "strip", "scoop", "tbsp", "tablespoon", "tsp")):
            priority = 20
        elif "oz" in low or "g " in low or "lb" in low:
            priority = 80
        cand = (priority, seq, grams, clean_label)
        if best is None or (cand[0], cand[1]) < (best[0], best[1]):
            best = (cand[0], cand[1], cand[2], cand[3])  # type: ignore[assignment]
    if best is None:
        return None, None
    grams = best[2]
    label = best[3]
    if len(label) > 48:
        label = label[:45].rstrip(" ,(") + "..."
    return round(grams, 1), label


def _is_valid_usda_zip(path: Path) -> bool:
    if not path.is_file() or path.stat().st_size <= 100_000:
        return False
    try:
        with zipfile.ZipFile(path) as zf:
            basenames = {name.split("/")[-1] for name in zf.namelist()}
            return "food.csv" in basenames and "food_nutrient.csv" in basenames
    except zipfile.BadZipFile:
        return False


def ensure_zip(dataset_key: str, cache_dir: Path, allow_download: bool) -> Path:
    info = DATASETS[dataset_key]
    cache_dir.mkdir(parents=True, exist_ok=True)
    path = cache_dir / info["filename"]
    if _is_valid_usda_zip(path):
        return path
    if not allow_download:
        raise FileNotFoundError(
            f"Missing or incomplete cached USDA archive {path} (run without --offline to download)"
        )
    print(f"Downloading {info['label']} ({info['url']}) ...", file=sys.stderr)
    tmp = path.with_suffix(".zip.part")
    req = urllib.request.Request(info["url"], headers={"User-Agent": "noop-food-catalog-builder/1.0"})
    with urllib.request.urlopen(req, timeout=120) as resp, open(tmp, "wb") as out:
        while True:
            chunk = resp.read(1 << 16)
            if not chunk:
                break
            out.write(chunk)
    if not _is_valid_usda_zip(tmp):
        tmp.unlink(missing_ok=True)
        raise RuntimeError(f"Downloaded USDA archive from {info['url']} is missing food.csv / food_nutrient.csv")
    tmp.replace(path)
    return path


def load_dataset(dataset_key: str, zip_path: Path) -> List[UsdaFood]:
    info = DATASETS[dataset_key]
    wanted_dtype = info["data_type"]
    foods: Dict[int, UsdaFood] = {}

    with zipfile.ZipFile(zip_path) as zf:
        files = {name.split("/")[-1]: name for name in zf.namelist() if name.endswith(".csv")}

        # 1. Measure units
        measure_units: Dict[str, str] = {}
        if "measure_unit.csv" in files:
            with zf.open(files["measure_unit.csv"]) as fh:
                for row in csv.DictReader(io.TextIOWrapper(fh, "utf-8")):
                    uid = row.get("id", "").strip()
                    uname = row.get("name", "").strip()
                    if uid and uname and uname.lower() != "undetermined":
                        measure_units[uid] = uname

        # 1b. Nutrient ID -> canonical nutrient_nbr lookup (handles both nutrient.id and direct nutrient_nbr).
        nid_to_nbr: Dict[str, str] = {nbr: nbr for nbr in WANTED_NUTRIENT_NBRS}
        if "nutrient.csv" in files:
            with zf.open(files["nutrient.csv"]) as fh:
                for row in csv.DictReader(io.TextIOWrapper(fh, "utf-8")):
                    nid = (row.get("id") or "").strip()
                    nbr = (row.get("nutrient_nbr") or "").strip()
                    if nid and nbr in WANTED_NUTRIENT_NBRS:
                        nid_to_nbr[nid] = nbr

        # 2. Foods
        with zf.open(files["food.csv"]) as fh:
            for row in csv.DictReader(io.TextIOWrapper(fh, "utf-8")):
                if row.get("data_type") != wanted_dtype:
                    continue
                try:
                    fdc_id = int(row["fdc_id"])
                except (KeyError, ValueError):
                    continue
                raw_desc = (row.get("description") or "").strip()
                if not raw_desc:
                    continue
                cat_id = (row.get("food_category_id") or "").strip()

                if dataset_key == "sr_legacy":
                    if cat_id in SR_EXCLUDED_CATEGORIES:
                        continue
                    if SR_BRAND_NOISE_RE.search(raw_desc):
                        continue
                    group = sr_category_to_group(cat_id, raw_desc)
                elif dataset_key == "foundation":
                    if cat_id in SR_EXCLUDED_CATEGORIES:
                        continue
                    group = sr_category_to_group(cat_id, raw_desc)
                else:  # survey (FNDDS)
                    try:
                        cnum = int(cat_id)
                        if 9000 <= cnum < 9800:
                            continue
                    except ValueError:
                        pass
                    if FNDDS_EXCLUDED_RE.search(raw_desc):
                        continue
                    group = wweia_to_group(cat_id, raw_desc)

                clean_name = clean_description(raw_desc, dataset_key)
                if len(clean_name) < 2:
                    continue
                foods[fdc_id] = UsdaFood(
                    fdc_id=fdc_id,
                    dataset=dataset_key,
                    raw_name=raw_desc,
                    clean_name=clean_name,
                    group=group,
                )

        # 3. Portions
        portions_by_id: Dict[int, List[Tuple[int, str, float]]] = {}
        if "food_portion.csv" in files:
            with zf.open(files["food_portion.csv"]) as fh:
                for row in csv.DictReader(io.TextIOWrapper(fh, "utf-8")):
                    try:
                        fdc_id = int(row["fdc_id"])
                    except (KeyError, ValueError):
                        continue
                    if fdc_id not in foods:
                        continue
                    try:
                        gw = float(row.get("gram_weight") or 0)
                    except ValueError:
                        continue
                    if gw <= 0:
                        continue
                    try:
                        seq = int(row.get("seq_num") or 99)
                    except ValueError:
                        seq = 99
                    desc = (row.get("portion_description") or "").strip()
                    if not desc:
                        amt_raw = (row.get("amount") or "").strip()
                        unit_id = (row.get("measure_unit_id") or "").strip()
                        unit_name = measure_units.get(unit_id, "")
                        mod = (row.get("modifier") or "").strip()
                        # In FNDDS, numeric modifier codes aren't human text.
                        if mod.isdigit():
                            mod = ""
                        amt_str = ""
                        if amt_raw:
                            try:
                                fv = float(amt_raw)
                                amt_str = str(int(fv)) if fv.is_integer() else fmt_num(fv)
                            except ValueError:
                                amt_str = amt_raw
                        parts = [p for p in (amt_str, unit_name, mod) if p]
                        desc = " ".join(parts)
                    if desc:
                        portions_by_id.setdefault(fdc_id, []).append((seq, desc, gw))

        for fdc_id, plist in portions_by_id.items():
            sg, sl = pick_best_portion(plist)
            if sg is not None:
                foods[fdc_id].serving_g = sg
                foods[fdc_id].serving_label = sl

        # 4. Nutrients
        aux_by_id: Dict[int, Dict[str, float]] = {}
        with zf.open(files["food_nutrient.csv"]) as fh:
            for row in csv.DictReader(io.TextIOWrapper(fh, "utf-8")):
                try:
                    fdc_id = int(row["fdc_id"])
                except (KeyError, ValueError):
                    continue
                if fdc_id not in foods:
                    continue
                raw_nid = (row.get("nutrient_id") or "").strip()
                nbr = nid_to_nbr.get(raw_nid)
                if nbr is None:
                    continue
                amt_raw = row.get("amount")
                if not amt_raw:
                    continue
                try:
                    val = float(amt_raw)
                except ValueError:
                    continue
                if val < 0:
                    continue
                if nbr in DIRECT_NUTRIENT_NBRS:
                    foods[fdc_id].nutrients[DIRECT_NUTRIENT_NBRS[nbr]] = val
                else:
                    aux_by_id.setdefault(fdc_id, {})[nbr] = val

        # Derive fallbacks (Atwater kcal, Total Sugars, Vitamin D IU, Omega-3 sum, Salt from Sodium).
        for fdc_id, food in foods.items():
            aux = aux_by_id.get(fdc_id, {})
            n = food.nutrients
            if "energy_kcal" not in n:
                if "957" in aux:
                    n["energy_kcal"] = aux["957"]
                elif "958" in aux:
                    n["energy_kcal"] = aux["958"]
                elif "268" in aux:
                    n["energy_kcal"] = aux["268"] / 4.184
            if "sugar_g" not in n and "269.3" in aux:
                n["sugar_g"] = aux["269.3"]
            if "vitamin_d_ug" not in n and "324" in aux:
                n["vitamin_d_ug"] = aux["324"] / 40.0
            if "sodium_mg" in n:
                n["salt_g"] = n["sodium_mg"] * 2.5 / 1000.0
            # Omega-3 = ALA (851 or fallback 619) + EPA (629) + DPA (631) + DHA (621).
            ala = aux.get("851", aux.get("619"))
            epa = n.get("epa_g")
            dpa = aux.get("631")
            dha = n.get("dha_g")
            o3_parts = [v for v in (ala, epa, dpa, dha) if v is not None]
            if o3_parts:
                n["omega3_g"] = sum(o3_parts)

    # Keep only foods with valid energy_kcal and at least one macro.
    valid = [
        f
        for f in foods.values()
        if "energy_kcal" in f.nutrients
        and any(m in f.nutrients for m in ("protein_g", "carbs_g", "fat_g"))
    ]
    return valid


def merge_and_deduplicate(
    foundation: List[UsdaFood],
    survey: List[UsdaFood],
    sr_legacy: List[UsdaFood],
) -> List[UsdaFood]:
    """Combine FNDDS Survey + Foundation + filtered SR Legacy, deduplicating identical normalized names."""
    # Priority order: Foundation (lab-measured whole foods) -> Survey FNDDS (as-consumed dishes) -> SR Legacy.
    by_key: Dict[str, UsdaFood] = {}
    ordered_inputs = [
        sorted(foundation, key=lambda f: f.fdc_id),
        sorted(survey, key=lambda f: f.fdc_id),
        sorted(sr_legacy, key=lambda f: f.fdc_id),
    ]
    for group in ordered_inputs:
        for food in group:
            key = norm_key(food.clean_name)
            if not key:
                continue
            existing = by_key.get(key)
            if existing is None:
                by_key[key] = food
            else:
                # Borrow any missing nutrients or missing household portion from duplicate record.
                for col, val in food.nutrients.items():
                    if col not in existing.nutrients:
                        existing.nutrients[col] = val
                if existing.serving_g is None and food.serving_g is not None:
                    existing.serving_g = food.serving_g
                    existing.serving_label = food.serving_label

    # Stable deterministic ordering: fdc_id ascending.
    return sorted(by_key.values(), key=lambda f: f.fdc_id)


def write_catalog(foods: List[UsdaFood], out_tsv: Path, out_json: Path, input_hashes: Dict[str, str]) -> None:
    out_tsv.parent.mkdir(parents=True, exist_ok=True)
    header = META_COLUMNS + NUTRIENT_COLUMNS

    buf = io.StringIO()
    buf.write("\t".join(header) + "\n")
    for food in foods:
        row: List[str] = [
            f"fdc:{food.fdc_id}",
            "usda",
            food.clean_name,
            food.clean_name,
            "",  # brand
            food.group,
            "",  # nova
            fmt_num(food.serving_g) if food.serving_g is not None else "",
            food.serving_label or "",
        ]
        for col in NUTRIENT_COLUMNS:
            val = food.nutrients.get(col)
            row.append(fmt_num(val) if val is not None else "")
        buf.write("\t".join(row) + "\n")

    tsv_bytes = buf.getvalue().encode("utf-8")
    out_tsv.write_bytes(tsv_bytes)
    table_sha = hashlib.sha256(tsv_bytes).hexdigest()

    meta = {
        "tableFormat": TABLE_FORMAT,
        "source": "usda",
        "version": "FNDDS 2021-2023 + Foundation 2026-04 + SR Legacy 2018-04",
        "rows": len(foods),
        "licence": "CC0 1.0",
        "citation": (
            "U.S. Department of Agriculture, Agricultural Research Service. "
            "FoodData Central (Survey Foods FNDDS 2021-2023, Foundation Foods, SR Legacy). "
            "Public Domain (CC0 1.0 Universal)."
        ),
        "doi": "10.15482/USDA.ADC/1529216",
        "publisher": "U.S. Department of Agriculture, Agricultural Research Service",
        "url": "https://fdc.nal.usda.gov",
        "inputSha256": hashlib.sha256(
            "".join(f"{k}:{v}\n" for k, v in sorted(input_hashes.items())).encode("utf-8")
        ).hexdigest(),
        "tableSha256": table_sha,
    }
    out_json.write_text(json.dumps(meta, indent=2) + "\n", encoding="utf-8")


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        while True:
            chunk = fh.read(1 << 20)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Build bundled CC0 USDA FoodData Central catalog TSV.")
    parser.add_argument(
        "--cache-dir",
        type=Path,
        default=Path("/tmp/usda-fdc-cache"),
        help="Directory to cache downloaded USDA ZIP archives.",
    )
    parser.add_argument(
        "--out-dir",
        type=Path,
        default=Path("noop-android/Packages/StrandCore/Sources/StrandCore/Resources"),
        help="Output directory for food-usda.tsv and food-usda.json.",
    )
    parser.add_argument(
        "--offline",
        action="store_true",
        help="Fail instead of downloading if archives are missing from --cache-dir.",
    )
    args = parser.parse_args(argv)

    zips = {k: ensure_zip(k, args.cache_dir, allow_download=not args.offline) for k in ("survey", "foundation", "sr_legacy")}
    input_hashes = {k: sha256_file(p) for k, p in zips.items()}

    foundation = load_dataset("foundation", zips["foundation"])
    survey = load_dataset("survey", zips["survey"])
    sr_legacy = load_dataset("sr_legacy", zips["sr_legacy"])
    merged = merge_and_deduplicate(foundation, survey, sr_legacy)

    out_tsv = args.out_dir / "food-usda.tsv"
    out_json = args.out_dir / "food-usda.json"
    write_catalog(merged, out_tsv, out_json, input_hashes)

    tsv_size = out_tsv.stat().st_size
    with_portions = sum(1 for f in merged if f.serving_g is not None)
    print(
        f"Built {out_tsv} ({len(merged)} rows: foundation={len(foundation)}, survey={len(survey)}, "
        f"sr_legacy={len(sr_legacy)}; portions={with_portions}/{len(merged)}; "
        f"uncompressed={tsv_size / (1024 * 1024):.2f} MiB)"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
