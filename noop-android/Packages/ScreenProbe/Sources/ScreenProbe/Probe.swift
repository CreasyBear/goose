import GooseScreenInterfaces
func accept(_ day: LogicalDay) {}
func take(_ id: StrapId) {}
func read(_ context: ReadContext) -> DayState { context.day }
func render(_ state: DayState, _ compound: CompoundId, _ context: ReadContext) {
    accept(state.day)
    take(state.strap)
    _ = read(context)
}
func bad(_ x: LoadState) { switch x { case .loading, .missing, .ready, .failed: break } }
