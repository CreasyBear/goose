@testable import GooseBiohack
import Testing

// Port of `PkFoodBridgeTest`.

private let t0: Int64 = 1_760_000_000

private func extract(_ id: String, _ name: String, brand: String? = nil, grams: Double? = nil, alcohol: Double? = nil) throws -> [FoodDerivedDose] {
    try CoreFoodPkExtractor.extract(entryId: id, loggedAtEpochSec: t0, name: name, brand: brand, grams: grams, alcoholGrams: alcohol)
}

private func caffeineMg(_ id: String, _ name: String, brand: String? = nil, grams: Double?) throws -> Double? {
    let doses = try extract(id, name, brand: brand, grams: grams)
    return doses.count == 1 && doses[0].compoundId == "caffeine" ? doses[0].quantity.amount : nil
}

@Test func measuredAlcoholExtractsEthanolAboveOneGram() throws {
    let beer = try extract("entry_beer_1", "Craft IPA", grams: 355, alcohol: 16.5)
    #expect(beer.count == 1)
    let d = try #require(beer.first)
    #expect(d.compoundId == "ethanol" && d.sourceKind == .foodLogMeasured && d.quantity.unit == .g && d.quantity.amount == 16.5)
    #expect(d.externalRefId == "food:entry_beer_1:ethanol")
    #expect(try extract("e_1g", "Light Shandy", alcohol: 1.0).map(\.quantity.amount) == [1.0])
    #expect(try extract("e_na", "Non-Alcoholic Beer", alcohol: 0.99).isEmpty)
    #expect(throws: PkInvalidArgument.self) { _ = try extract(" ", "Coffee") }
}

@Test func allUsdaCaffeineCategoriesScaleAndFallBack() throws {
    let cases: [(String, String, String?, Double, Double, Double)] = [
        ("c1", "Double Espresso", nil, 60, 127.2, 64), ("c2", "Ristretto Shot", nil, 30, 63.6, 64), ("c3", "Cortado", nil, 100, 212, 64),
        ("c4", "Espresso Macchiato", nil, 50, 106, 64), ("c5", "Cold Brew Coffee", nil, 300, 255, 180), ("c6", "Nitro Cold Brew", nil, 200, 170, 180),
        ("c7", "Iced Matcha Beverage", nil, 240, 84, 70), ("c8", "Oat Milk Latte", nil, 300, 96, 75), ("c9", "Cappuccino", nil, 200, 64, 75),
        ("c10", "Flat White", nil, 200, 64, 75), ("c11", "Iced Mocha", nil, 250, 80, 75), ("c12", "Pour Over Coffee", nil, 250, 100, 95),
        ("c13", "Americano", nil, 300, 120, 95), ("c14", "Filterkaffee", nil, 200, 80, 95), ("c15", "Zero Ultra", "Monster", 500, 160, 80),
        ("c16", "Red Bull Sugarfree", nil, 250, 80, 80), ("c17", "Sparkling Orange", "Celsius", 355, 113.6, 80),
        ("c18", "Yerba Mate Traditional", nil, 250, 87.5, 80), ("c19", "Earl Grey Black Tea", nil, 250, 50, 48),
        ("c20", "Schwarztee", nil, 300, 60, 48), ("c21", "Spiced Chai Tea", nil, 240, 48, 48), ("c22", "Sencha Green Tea", nil, 250, 30, 28),
        ("c23", "Bio Grüntee", nil, 300, 36, 28), ("c24", "Oolong Tea", nil, 200, 24, 28), ("c25", "Diet Pepsi", nil, 355, 35.5, 36),
        ("c26", "Dr. Pepper Zero", nil, 355, 35.5, 36), ("c27", "Mountain Dew", nil, 355, 35.5, 36),
    ]
    for (id, name, brand, grams, scaled, fallback) in cases {
        let doses = try extract(id, name, brand: brand, grams: grams)
        #expect(doses.count == 1, "\(name)")
        let d = try #require(doses.first)
        #expect(d.compoundId == "caffeine" && d.sourceKind == .foodLogEstimated && d.quantity.unit == .mg)
        #expect(near(d.quantity.amount, scaled, 1e-6), "\(name)")
        #expect(d.externalRefId == "food:\(id):caffeine")
        #expect(near(try caffeineMg(id, name, brand: brand, grams: nil) ?? .nan, fallback, 1e-6), "\(name) fallback")
    }
}

@Test func hardExclusionsSuppressDecafCaffeineFreeAndHerbal() throws {
    let excluded: [(String, String?)] = [
        ("Decaf Espresso", nil), ("Decaffeinated Green Tea", nil), ("Caffeine-Free Diet Coke", nil), ("Caffeine Free Cola", nil),
        ("Black Tea Without Caffeine", nil), ("Coffee (No Caffeine)", nil), ("Kaffee Koffeinfrei", nil), ("Entkoffeiniert Espresso", nil),
        ("Herbal Tea Blend", nil), ("Rooibos Chai", nil), ("Chamomile Tea", nil), ("Peppermint Infusion", nil), ("Iced Hibiscus Tea", nil),
        ("Fresh Ginger Tea", nil), ("Roasted Barley Tea", nil), ("Evening Tisane", nil), ("Cold Brew", "Decaf Roasters"),
    ]
    for (i, (name, brand)) in excluded.enumerated() { #expect(try extract("ex_\(i)", name, brand: brand, grams: 250).isEmpty, "\(name)") }
    #expect(try extract("food_1", "Grilled Salmon & Broccoli", grams: 300).isEmpty)
    #expect(try extract("food_2", "Sparkling Water", grams: 500).isEmpty)
}

@Test func halfCaffHalvesScaledAndFallbackAmounts() throws {
    for (i, name) in ["Half-Caff Drip Coffee", "Half Caff Americano", "Coffee with Half the Caffeine",
                      "Brewed Coffee (50% less caffeine)", "Kaffee Koffeinreduziert"].enumerated() {
        let scaled = try #require(try extract("hc_\(i)", name, grams: 250).first)
        #expect(near(scaled.quantity.amount, 50, 1e-6) && scaled.matchedRuleLabel == "Estimated · half-caff", "\(name)")
        #expect(near(try caffeineMg("hcf_\(i)", name, grams: nil) ?? .nan, 47.5, 1e-6), "\(name)")
    }
}

@Test func matchaDryVsPreparedAndTheTenToSixHundredClamp() throws {
    #expect(try caffeineMg("m_2g", "Ceremonial Matcha Powder", grams: 2) == 64)
    #expect(try caffeineMg("m_10g", "Matcha Powder", grams: 10) == 320)
    #expect(near(try caffeineMg("m_200g", "Matcha Latte", grams: 200) ?? .nan, 70, 1e-6))
    #expect(try caffeineMg("clamp_lo", "Cola", grams: 20) == 10)
    #expect(try caffeineMg("clamp_hi", "Espresso Jug", grams: 500) == 600)
}

@Test func cocktailsEmitBothCompoundsWithDistinctRefIds() throws {
    let martini = try extract("cocktail_42", "Espresso Martini", grams: 45, alcohol: 14)
    #expect(martini.count == 2)
    let eth = try #require(martini.first { $0.compoundId == "ethanol" }), caf = try #require(martini.first { $0.compoundId == "caffeine" })
    #expect(eth.sourceKind == .foodLogMeasured && eth.quantity.amount == 14 && eth.externalRefId == "food:cocktail_42:ethanol")
    #expect(caf.sourceKind == .foodLogEstimated && near(caf.quantity.amount, 95.4, 1e-6) && caf.externalRefId == "food:cocktail_42:caffeine")
    let rum = try extract("cocktail_43", "Rum & Coke", grams: 250, alcohol: 14)
    #expect(Set(rum.map(\.externalRefId)) == ["food:cocktail_43:ethanol", "food:cocktail_43:caffeine"])
    #expect(near(rum.first { $0.compoundId == "caffeine" }?.quantity.amount ?? .nan, 25, 1e-6))
    let decaf = try extract("cocktail_44", "Decaf Espresso Martini", grams: 120, alcohol: 14)
    #expect(decaf.map(\.compoundId) == ["ethanol"] && decaf.first?.externalRefId == "food:cocktail_44:ethanol")
    let event = try caf.toDoseEvent()
    #expect(event.sourceKind == .foodLogEstimated && event.externalRefId == "food:cocktail_42:caffeine" && !event.userModified)
    #expect(near(event.doseMg, 95.4, 1e-6) && event.id == "food:cocktail_42:caffeine" && event.halfLifeHours == 5.5)
}

@Test func nonBeveragesSubstitutesAndNitroBeersNeverEmitCaffeine() throws {
    let names = [
        "Coffee cake, yeast type", "Cake, coffeecake, cinnamon with crumb topping, commercially prepared", "Bread, Spanish coffee",
        "Coffee creamer", "Coffee creamer, liquid, flavored", "Cream, fluid, light (coffee cream or table cream)",
        "Oil, industrial, coconut (hydrogenated), used for whipped toppings and coffee whiteners", "Coffee substitute",
        "Beverages, coffee substitute, cereal grain beverage, prepared with water", "Kaffeeersatz (Getränk)", "Zichorienkaffee (Getränk)",
        "Kaffee-Ersatz", "Speiseeis Kaffee, in Waffeltüte", "Kaffeeeis", "Coffee Ice Cream", "Espresso Gelato", "Mocha Cookie", "Coffee Muffin",
        "Candies, dark chocolate coated coffee beans", "Pralinen gefüllt mit Kaffee", "Zartbitter-/Halbbitterschokolade, mit Mokka/Kaffee",
        "Espresso Syrup", "Coffee Sauce", "Coffee Yogurt", "Joghurt mind. 3,5 % Fett, mit Kaffeezubereitung, gesüßt", "Coffee Pudding",
        "Coffee Protein Bar", "Dark Chocolate", "Tea Tree Oil", "Turmeric Latte", "Guinness Nitro", "Nitro Stout", "Coffee Ale",
        "Espresso Lager", "Nitro Beer",
    ]
    for (i, name) in names.enumerated() { #expect(try extract("nb_\(i)", name, grams: 250).isEmpty, "\(name)") }
    let stout = try extract("beer_nitro_1", "Nitro Stout", grams: 473, alcohol: 18)
    #expect(stout.map(\.compoundId) == ["ethanol"] && stout.first?.quantity.amount == 18)
    #expect(near(try caffeineMg("nc_1", "Nitro Coffee", grams: 200) ?? .nan, 170, 1e-6))
}

@Test func milkMacchiatosUseMilkDrinkConcentration() throws {
    #expect(near(try caffeineMg("bls_lm", "Latte macchiato (Getränk) mit Milch 3,5 % Fett", grams: 250) ?? .nan, 80, 1e-6))
    #expect(near(try caffeineMg("cm_1", "Caramel Macchiato", grams: 350) ?? .nan, 112, 1e-6))
    #expect(near(try caffeineMg("vm_1", "Vanilla Macchiato", grams: 300) ?? .nan, 96, 1e-6))
    #expect(near(try caffeineMg("im_1", "Iced Macchiato", grams: 300) ?? .nan, 96, 1e-6))
    #expect(near(try caffeineMg("cm_fb", "Caramel Macchiato", grams: nil) ?? .nan, 75, 1e-6))
    #expect(near(try caffeineMg("em_1", "Espresso Macchiato", grams: 50) ?? .nan, 106, 1e-6))
    #expect(near(try caffeineMg("um_1", "Coffee, macchiato", grams: 50) ?? .nan, 106, 1e-6))
}

@Test func commaInvertedUsdaNamesAndBlsDrinks() throws {
    let cases: [(String, String, Double?, Double)] = [
        ("ut_g1", "Tea, green", 250, 30), ("ut_g2", "Tea, hot, leaf, green", 250, 30), ("ut_g3", "Tea, iced, bottled, green", nil, 28),
        ("ut_b1", "Tea, black", 250, 50), ("ut_b2", "Tea, hot, leaf, black", 250, 50), ("ut_b3", "Tea, iced, brewed, black, unsweetened", nil, 48),
        ("ut_o1", "Tea, oolong", 250, 30), ("uc_1", "Coffee, brewed", 250, 100), ("uc_2", "Coffee, instant, reconstituted", 250, 100),
        ("uc_3", "Coffee, espresso", 60, 127.2), ("bls_cola", "Colagetränk koffeinhaltig", 330, 33), ("bls_mate", "Mate-Tee (Getränk)", 250, 87.5),
    ]
    for (id, name, grams, mg) in cases { #expect(near(try caffeineMg(id, name, grams: grams) ?? .nan, mg, 1e-6), "\(name)") }
    #expect(try extract("ut_decaf", "Tea, hot, leaf, black, decaffeinated", grams: 250).isEmpty)
    #expect(try extract("bls_cola_cf", "Colagetränk koffeinfrei", grams: 330).isEmpty)
}
