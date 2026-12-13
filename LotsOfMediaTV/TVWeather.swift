import CoreLocation
import SwiftUI
import UIKit

struct TVWeatherPlace: Codable, Hashable, Identifiable {
    let name: String
    let latitude: Double
    let longitude: Double

    init(name: String, latitude: Double, longitude: Double) {
        self.name = name
        // Keep representative city coordinates at roughly neighborhood resolution.
        self.latitude = (latitude * 100).rounded() / 100
        self.longitude = (longitude * 100).rounded() / 100
    }

    var id: String { "\(name)|\(latitude),\(longitude)" }

    @MainActor static func search(_ query: String) async throws -> [Self] {
        let geocoder = CLGeocoder()
        let results = try await geocoder.geocodeAddressString("\(query), United States", in: nil)
        let places = results.compactMap { result -> Self? in
            guard ["US", "PR", "VI", "GU", "AS", "MP"].contains(result.isoCountryCode ?? ""),
                  let city = result.locality ?? result.subAdministrativeArea,
                  let coordinates = result.location?.coordinate else { return nil }
            let name = [city, result.administrativeArea].compactMap { $0 }.joined(separator: ", ")
            return Self(name: name, latitude: coordinates.latitude, longitude: coordinates.longitude)
        }
        var seen = Set<Self>()
        return Array(places.filter { seen.insert($0).inserted }.prefix(8))
    }
}

struct NWSWeatherClient {
    struct Grid: Codable {
        let forecast: URL?
        let forecastHourly: URL?
        let observationStations: URL?
    }

    struct Period: Codable, Identifiable {
        let number: Int
        let name: String
        let temperature: Int
        let temperatureUnit: String
        let shortForecast: String
        let detailedForecast: String?
        let startTime: Date
        let endTime: Date
        let isDaytime: Bool

        var id: Int { number }
        var degrees: String { "\(temperature)°\(temperatureUnit)" }
        var forecastDescription: String {
            guard let detailedForecast, !detailedForecast.isEmpty else { return shortForecast }
            return detailedForecast
        }
    }

    struct Conditions: Codable {
        let temperature: Int
        let summary: String
        let isDaytime: Bool
        let validUntil: Date
        let isForecast: Bool

        var degrees: String { "\(temperature)°F" }
    }

    struct Snapshot: Codable {
        let fetchedAt: Date
        let conditions: Conditions?
        let periods: [Period]

        func current(at date: Date) -> Conditions? {
            guard let conditions, conditions.validUntil > date else { return nil }
            return conditions
        }

        func upcoming(at date: Date) -> [Period] { periods.filter { $0.endTime > date } }
    }

    private struct Feature<T: Decodable>: Decodable { let properties: T }
    private struct Forecast: Decodable { let periods: [Period] }
    private struct Stations: Decodable {
        struct Station: Decodable { let stationIdentifier: String }
        let features: [Feature<Station>]
    }

    struct Observation: Decodable {
        struct Temperature: Decodable {
            let unitCode: String
            let value: Double?

            var fahrenheit: Int? {
                guard let value, value.isFinite else { return nil }
                switch unitCode {
                case "wmoUnit:degC": return Int(exactly: (value * 9 / 5 + 32).rounded())
                case "wmoUnit:degF": return Int(exactly: value.rounded())
                default: return nil
                }
            }
        }

        let temperature: Temperature
        let textDescription: String
        let timestamp: Date

        func conditions(at now: Date, daylight: Bool) -> Conditions? {
            let validUntil = timestamp.addingTimeInterval(2 * 3600)
            guard timestamp <= now.addingTimeInterval(300), validUntil > now,
                  !textDescription.isEmpty, let fahrenheit = temperature.fahrenheit else { return nil }
            return Conditions(temperature: fahrenheit, summary: textDescription, isDaytime: daylight,
                              validUntil: validUntil, isForecast: false)
        }
    }

    private static let session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.httpShouldSetCookies = false
        config.timeoutIntervalForRequest = 8
        config.timeoutIntervalForResource = 12
        return URLSession(configuration: config)
    }()

    static func grid(for place: TVWeatherPlace) async throws -> Grid {
        let path = "/points/\(place.latitude),\(place.longitude)"
        let response: Feature<Grid> = try await fetch(URL(string: "https://api.weather.gov" + path)!)
        return response.properties
    }

    static func weather(for grid: Grid) async throws -> Snapshot {
        async let forecast: Feature<Forecast>? = try? fetch(grid.forecast)
        async let observed = observation(at: grid.observationStations)
        let (daily, reading) = await (forecast, observed)
        try Task.checkCancellation()

        let now = Date()
        let periods = daily?.properties.periods.filter { $0.endTime > now } ?? []
        let currentPeriod = periods.first { $0.startTime <= now && $0.endTime > now }
        var conditions = reading?.conditions(at: now, daylight: currentPeriod?.isDaytime ?? true)
        if conditions == nil, let hourly: Feature<Forecast> = try? await fetch(grid.forecastHourly),
           let hour = hourly.properties.periods.first(where: { $0.startTime <= now && $0.endTime > now }),
           hour.temperatureUnit == "F" {
            conditions = Conditions(temperature: hour.temperature, summary: hour.shortForecast, isDaytime: hour.isDaytime,
                                    validUntil: hour.endTime, isForecast: true)
        }
        guard conditions != nil || !periods.isEmpty else { throw URLError(.cannotParseResponse) }
        return Snapshot(fetchedAt: now, conditions: conditions, periods: periods)
    }

    private static func observation(at url: URL?) async -> Observation? {
        guard let stations: Stations = try? await fetch(url) else { return nil }
        for node in stations.features.prefix(2) {
            guard !Task.isCancelled else { return nil }
            let id = node.properties.stationIdentifier
            guard !id.isEmpty, id.utf8.allSatisfy({ (48...57).contains($0) || (65...90).contains($0) }) else { continue }
            let latest = URL(string: "https://api.weather.gov/stations/\(id)/observations/latest")!
            if let response: Feature<Observation> = try? await fetch(latest),
               response.properties.conditions(at: Date(), daylight: true) != nil {
                return response.properties
            }
        }
        return nil
    }

    private static func fetch<T: Decodable>(_ url: URL?) async throws -> T {
        guard let url, url.scheme == "https", url.host == "api.weather.gov" else { throw URLError(.unsupportedURL) }
        var request = URLRequest(url: url)
        request.setValue("LotsOfMedia (LotsOfMedia@jwalter.net)", forHTTPHeaderField: "User-Agent")
        request.setValue("application/geo+json", forHTTPHeaderField: "Accept")
        let (data, response) = try await session.data(for: request)
        guard let http = response as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
            throw URLError(.badServerResponse)
        }
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .iso8601
        return try decoder.decode(T.self, from: data)
    }
}

@MainActor @Observable
final class TVWeatherStore {
    private struct Cache: Codable {
        let place: TVWeatherPlace
        var grid: NWSWeatherClient.Grid?
        var gridFetchedAt: Date?
        var snapshot: NWSWeatherClient.Snapshot?
    }

    private static let storageKey = "tv.home.weather"
    private var cache: Cache?
    private var lastAttempt: Date?
    private var requestID: UUID?
    private(set) var failed = false
    @ObservationIgnored private let defaults: UserDefaults

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        cache = defaults.data(forKey: Self.storageKey).flatMap { try? JSONDecoder().decode(Cache.self, from: $0) }
    }

    var place: TVWeatherPlace? { cache?.place }
    var isRefreshing: Bool { requestID != nil }
    var snapshot: NWSWeatherClient.Snapshot? {
        usableSnapshot(at: Date())
    }

    func usableSnapshot(at date: Date) -> NWSWeatherClient.Snapshot? {
        guard let snapshot = cache?.snapshot, date.timeIntervalSince(snapshot.fetchedAt) < 6 * 3600 else { return nil }
        return snapshot
    }

    func select(_ place: TVWeatherPlace?) {
        guard place != self.place else { return }
        requestID = nil
        lastAttempt = nil
        failed = false
        cache = place.map { Cache(place: $0) }
        persist()
    }

    func refresh(force: Bool = false) async {
        guard var next = cache, requestID == nil else { return }
        let now = Date()
        if !force {
            if let snapshot = next.snapshot, snapshot.current(at: now) != nil,
               now.timeIntervalSince(snapshot.fetchedAt) < 30 * 60 { return }
            let expired = next.snapshot?.conditions.map { $0.validUntil <= now } ?? false
            if let lastAttempt, now.timeIntervalSince(lastAttempt) < (expired ? 60 : 15 * 60) { return }
        }
        let id = UUID()
        requestID = id
        lastAttempt = now
        failed = false
        defer {
            if requestID == id {
                if Task.isCancelled { lastAttempt = nil }
                requestID = nil
            }
        }

        do {
            let grid: NWSWeatherClient.Grid
            if let saved = next.grid, let date = next.gridFetchedAt, now.timeIntervalSince(date) < 7 * 24 * 3600 {
                grid = saved
            } else {
                grid = try await NWSWeatherClient.grid(for: next.place)
                next.grid = grid
                next.gridFetchedAt = now
            }
            guard !Task.isCancelled, requestID == id else { return }
            var fresh = try await NWSWeatherClient.weather(for: grid)
            guard !Task.isCancelled, requestID == id else { return }
            if fresh.periods.isEmpty, let previous = usableSnapshot(at: now) {
                fresh = NWSWeatherClient.Snapshot(fetchedAt: fresh.fetchedAt, conditions: fresh.conditions,
                                                  periods: previous.upcoming(at: now))
            }
            if fresh.conditions == nil, let previous = usableSnapshot(at: now)?.conditions {
                fresh = NWSWeatherClient.Snapshot(fetchedAt: fresh.fetchedAt, conditions: previous, periods: fresh.periods)
            }
            next.snapshot = fresh
            cache = next
            persist()
        } catch {
            guard !Task.isCancelled, requestID == id else { return }
            // Retry grid discovery next time in case the office or grid changed.
            cache?.grid = nil
            persist()
            failed = true
        }
    }

    private func persist() {
        if let cache, let data = try? JSONEncoder().encode(cache) { defaults.set(data, forKey: Self.storageKey) }
        else { defaults.removeObject(forKey: Self.storageKey) }
    }
}

/// Connects the dashboard's clock and weather button to the native tvOS tab bar.
struct TVStatusTabAccessory: UIViewRepresentable {
    let date: Date
    let place: TVWeatherPlace?
    let conditions: NWSWeatherClient.Conditions?
    let openWeather: () -> Void

    func makeUIView(context: Context) -> Mount { Mount() }

    func updateUIView(_ view: Mount, context: Context) {
        view.updateClock(at: date)
        view.updateWeather(place: place, conditions: conditions)
        view.openWeather = openWeather
        view.attach()
    }

    static func dismantleUIView(_ view: Mount, coordinator: ()) {
        view.openWeather = nil
        view.detach()
    }

    final class Mount: UIView {
        var openWeather: (() -> Void)?

        private let button = UIButton(type: .system)
        private let clock = UIStackView()
        private let timeLabel = UILabel()
        private let dateLabel = UILabel()
        private var weatherIcon: String?

        override init(frame: CGRect) {
            super.init(frame: frame)

            var config = UIButton.Configuration.gray()
            config.cornerStyle = .capsule
            config.contentInsets = NSDirectionalEdgeInsets(top: 6, leading: 15, bottom: 6, trailing: 15)
            config.imagePadding = 9
            config.titleTextAttributesTransformer = UIConfigurationTextAttributesTransformer { attributes in
                var attributes = attributes
                attributes.font = .monospacedDigitSystemFont(ofSize: 25, weight: .semibold)
                return attributes
            }
            button.configuration = config
            button.accessibilityIdentifier = "tab-weather"
            button.accessibilityHint = String(localized: "Opens the weather forecast")
            button.addAction(UIAction { [weak self] _ in self?.openWeather?() }, for: .primaryActionTriggered)

            timeLabel.font = .monospacedDigitSystemFont(ofSize: 22, weight: .semibold)
            timeLabel.textColor = .label
            dateLabel.font = .systemFont(ofSize: 16, weight: .medium)
            dateLabel.textColor = .secondaryLabel
            for label in [timeLabel, dateLabel] {
                label.textAlignment = .center
                label.adjustsFontSizeToFitWidth = true
                label.minimumScaleFactor = 0.8
                clock.addArrangedSubview(label)
            }
            clock.axis = .vertical
            clock.spacing = 1
            clock.isLayoutMarginsRelativeArrangement = true
            clock.directionalLayoutMargins = NSDirectionalEdgeInsets(top: 4, leading: 8, bottom: 4, trailing: 8)
            clock.backgroundColor = UIColor.white.withAlphaComponent(0.10)
            clock.layer.cornerCurve = .continuous
            clock.layer.cornerRadius = 20
            clock.isAccessibilityElement = true
            clock.accessibilityTraits = .staticText
            clock.accessibilityIdentifier = "tab-clock"
        }

        required init?(coder: NSCoder) { nil }

        func updateClock(at date: Date) {
            let format = Date.FormatStyle(locale: .autoupdatingCurrent, calendar: .autoupdatingCurrent,
                                          timeZone: .autoupdatingCurrent)
            timeLabel.text = date.formatted(format.hour().minute())
            dateLabel.text = date.formatted(format.weekday(.abbreviated).month(.abbreviated).day())
            clock.accessibilityLabel = date.formatted(format.weekday(.wide).month(.wide).day().hour().minute())
        }

        func updateWeather(place: TVWeatherPlace?, conditions: NWSWeatherClient.Conditions?) {
            button.isHidden = place == nil
            guard let place else { return }
            let icon = weatherSymbol(conditions?.summary ?? "", daylight: conditions?.isDaytime ?? true)
            let title = conditions.map { reading in
                (reading.validUntil <= Date() ? "Last " : reading.isForecast ? "Est. " : "") + reading.degrees
            } ?? String(localized: "Weather")
            if var config = button.configuration, config.title != title || weatherIcon != icon {
                config.title = title
                config.image = UIImage(systemName: icon)
                button.configuration = config
                weatherIcon = icon
            }
            button.accessibilityLabel = [place.name, conditions?.degrees, conditions?.summary].compactMap { $0 }.joined(separator: ", ")
        }

        override func didMoveToWindow() {
            super.didMoveToWindow()
            if window == nil {
                detach()
            } else {
                attach()
                // SwiftUI can attach the background before UIKit finishes laying out the tab bar.
                DispatchQueue.main.async { [weak self] in self?.attach() }
            }
        }

        func attach() {
            guard openWeather != nil, let window, let bar = tabBar(in: window) else { return }
            mount(clock, in: bar.leadingAccessoryView, alignTrailing: true)
            if button.isHidden {
                button.removeFromSuperview()
            } else {
                let slot = bar.trailingAccessoryView
                slot.isUserInteractionEnabled = true
                mount(button, in: slot, alignTrailing: false)
            }
        }

        func detach() {
            clock.removeFromSuperview()
            button.removeFromSuperview()
        }

        private func mount(_ view: UIView, in slot: UIView, alignTrailing: Bool) {
            guard view.superview !== slot else { return }
            slot.addSubview(view)
            view.translatesAutoresizingMaskIntoConstraints = false
            let innerEdge = alignTrailing
                ? view.trailingAnchor.constraint(equalTo: slot.trailingAnchor)
                : view.leadingAnchor.constraint(equalTo: slot.leadingAnchor)
            NSLayoutConstraint.activate([
                innerEdge,
                view.widthAnchor.constraint(lessThanOrEqualTo: slot.widthAnchor),
                view.centerYAnchor.constraint(equalTo: slot.centerYAnchor),
                view.heightAnchor.constraint(lessThanOrEqualTo: slot.heightAnchor)
            ])
        }

        private func tabBar(in view: UIView) -> UITabBar? {
            if let bar = view as? UITabBar { return bar }
            for child in view.subviews {
                if let bar = tabBar(in: child) { return bar }
            }
            return nil
        }
    }
}

struct TVWeatherSettingsView: View {
    private struct Search: Hashable { let text: String; let id = UUID() }

    @Environment(TVSession.self) private var session
    @Environment(\.dismiss) private var dismiss
    @State private var query = ""
    @State private var search: Search?
    @State private var matches: [TVWeatherPlace] = []
    @State private var message: String?
    @State private var searching = false

    var body: some View {
        TVPageScrollView {
            VStack(alignment: .leading, spacing: 24) {
                Text("Menu Weather").font(TVTheme.title(56))
                Text("Choose a U.S. city or ZIP code for this Apple TV user.").foregroundStyle(.secondary)
                if let place = session.weather.place {
                    Text("Current location: \(place.name)").font(.headline)
                }
                HStack(spacing: 24) {
                    TextField("City, State or ZIP Code", text: $query)
                        .frame(width: 720)
                        .submitLabel(.search)
                        .onSubmit(beginSearch)
                    Button("Search", action: beginSearch)
                        .buttonStyle(TVActionStyle())
                        .disabled(query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || searching)
                }
                if searching { ProgressView("Looking up your city…") }
                if let message { Text(message).foregroundStyle(.secondary) }
                ForEach(matches) { place in
                    Button {
                        session.weather.select(place)
                        dismiss()
                    } label: { Label(place.name, systemImage: "mappin.circle") }
                    .buttonStyle(TVActionStyle())
                }
                HStack(spacing: 24) {
                    if session.weather.place != nil {
                        Button(role: .destructive) {
                            session.weather.select(nil)
                            dismiss()
                        } label: { Label("Turn Off Weather", systemImage: "cloud.slash") }
                    }
                    Button("Done", role: .cancel) { dismiss() }
                }
                .buttonStyle(TVActionStyle())
                Text("Apple looks up the city. Forecasts are provided by the National Weather Service.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            .padding(80)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .background(TVTheme.background.ignoresSafeArea())
        .task(id: search) {
            guard let request = search else { return }
            searching = true
            defer { if search == request { searching = false } }
            do {
                let results = try await TVWeatherPlace.search(request.text)
                guard !Task.isCancelled, search == request else { return }
                matches = results
                if results.isEmpty { message = "No U.S. location found. Try a city with its state or a five-digit ZIP code." }
            } catch {
                guard !Task.isCancelled, search == request else { return }
                message = "Couldn't find that location. Check the spelling or try a city and state."
            }
        }
        .onChange(of: query) {
            search = nil
            matches = []
            message = nil
            searching = false
        }
    }

    private func beginSearch() {
        let text = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty, !searching else { return }
        if text.count > 80 {
            message = "Enter a city and state or a five-digit ZIP code."
            return
        }
        message = nil
        matches = []
        search = Search(text: text)
    }
}

struct TVWeatherForecastView: View {
    @Environment(TVSession.self) private var session
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        TVPageScrollView {
            VStack(alignment: .leading, spacing: 27) {
                HStack {
                    Text(session.weather.place?.name ?? "Weather").font(TVTheme.title(56))
                    Spacer()
                    Button("Done", role: .cancel) { dismiss() }.buttonStyle(TVActionStyle())
                }
                if let snapshot = session.weather.snapshot {
                    if let current = snapshot.conditions {
                        Label("\(current.degrees) · \(current.summary)",
                              systemImage: weatherSymbol(current.summary, daylight: current.isDaytime))
                            .font(.title2.weight(.semibold))
                        Text(current.validUntil <= Date() ? "Last available reading" :
                            current.isForecast ? "Hourly forecast" : "Nearby weather station")
                            .font(.caption).foregroundStyle(.secondary)
                    }
                    HStack(spacing: 16) {
                        Text("Weather data from NOAA’s National Weather Service")
                        Text("Checked \(snapshot.fetchedAt, format: .dateTime.month(.abbreviated).day().hour().minute())")
                    }
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    let forecast = snapshot.upcoming(at: Date())
                    if forecast.isEmpty {
                        Text("Extended forecast unavailable.").foregroundStyle(.secondary)
                    } else {
                        ForEach(forecast.prefix(10)) { period in
                            Divider()
                            HStack(alignment: .top, spacing: 28) {
                                VStack(alignment: .leading, spacing: 6) {
                                    Text(period.name).font(.headline)
                                    Text(period.degrees).font(.title3.weight(.semibold)).monospacedDigit()
                                }
                                .frame(width: 380, alignment: .leading)
                                Text(period.forecastDescription)
                                    .foregroundStyle(.secondary)
                            }
                            .padding(.vertical, 8)
                        }
                    }
                } else if session.weather.isRefreshing {
                    ProgressView("Loading forecast…")
                } else {
                    Text("Weather is temporarily unavailable.").foregroundStyle(.secondary)
                }
                if session.weather.failed {
                    Button("Refresh Weather") { Task { await session.weather.refresh(force: true) } }
                        .buttonStyle(TVActionStyle())
                }
            }
            .padding(80)
        }
        .background(TVTheme.background.ignoresSafeArea())
        .task { await session.weather.refresh() }
    }
}

private func weatherSymbol(_ description: String, daylight: Bool) -> String {
    let text = description.lowercased()
    if text.contains("thunder") { return "cloud.bolt.rain.fill" }
    if text.contains("snow") || text.contains("sleet") || text.contains("ice") { return "cloud.snow.fill" }
    if text.contains("rain") || text.contains("shower") || text.contains("drizzle") { return "cloud.rain.fill" }
    if text.contains("fog") || text.contains("haze") || text.contains("smoke") { return "cloud.fog.fill" }
    if text.contains("partly") || text.contains("mostly sunny") { return daylight ? "cloud.sun.fill" : "cloud.moon.fill" }
    if text.contains("cloud") || text.contains("overcast") { return "cloud.fill" }
    if text.contains("clear") || text.contains("sunny") { return daylight ? "sun.max.fill" : "moon.stars.fill" }
    return "cloud.sun"
}
