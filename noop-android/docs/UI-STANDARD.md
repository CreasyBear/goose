# Goose pages

Start with a working screen and keep its layout, data, navigation and feedback.

| New page | Starting point |
| --- | --- |
| Dose, stack, meal or workout | `GooseWorkoutDetailScreen` and `DoseDetailContent` |
| Repeated sessions, doses, meals or items | `GooseMetricDrilldownScreen` and `FoodItemHistoryContent` |
| Calendar week | `NamedWeekHeader` and `NamedWeekPanel` |
| Sleep night or week | `GooseSleepScreen` and its hypnogram |
| Recovery or health | `GooseRecoveryDetailScreen` and `GooseHealthMonitorBody` |
| Food, energy or plan | `FoodLogTabContent`, `EnergyTabContent` or `GooseFoodPlanTab` |
| Scheduled stacks or substances overview | `DoseStackAndCabinetBody` or `GoosePkScreen` |

## Page shape

Give the main component about three fifths of the first screen. Lead with one number.
Rule for new pages: keep 16 dp at both edges, 10–12 dp between panels, and at most two screens of content.
Open detail from its row. Rule, not yet true on every page: Back returns to the same day and selection.
Use short labels and counts. Keep explanatory sentences out of the area below charts.
Use underlined tabs for choices. Avoid pills and badges.

## Shared components

| Use | Component |
| --- | --- |
| Pushed page title and Back | `GooseSubpageHeader` |
| Label, large value, unit and target or usual | `GooseHeroBlock` |
| Instrument panel with a label and optional right-hand value | `GooseInstrumentPanel` |
| Equal-width metrics with optional actions | `GooseStatStrip` and `GooseStatCell` |
| One value and its change | `GooseInstrumentKvRow` |
| Personal range, bounds and current position | `GooseUsualRangeTrack` |
| History bars, steps, lines, targets, markers, usual bands and scrub | `GooseScrubbableChart` with `GooseChartSeries` |
| Chart readout and range selection | `GooseChartHudHeader` and `GooseRangeStrip` |
| Day clock with meals, wearables and doses | `GooseUnifiedDayProfileChart` |
| Substance levels | `GoosePkVerticalWaterfall` or `GoosePkLuminanceStrip` |
| List, activity and section | `GooseHairlineRow`, `GooseActivityRow` and `GooseSectionHeader` |
| Tabs within a page | `GooseUnderlineTabs` |
| Empty, status and source | `GooseEmptyState`, `GooseStatusStrip` and `GooseProvenanceCaption` |

Use the existing `GooseType` styles and `GooseTheme.tokens` colours.
Capture both a populated page and the view for someone who logs nothing.
Use `GooseRealisticFixture` for synthetic measurements, meals and doses. Show plausible variation
across at least 20 observations and several timed events. Keep gaps visible.
An independent checker reviews every page against this standard and compares it with its working sibling.
