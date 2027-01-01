//! Offline reverse geocoding: GPS coordinates → place, region, country.
//!
//! Data: GeoNames `cities1000` + `admin1CodesASCII` (+ German names), prepared by
//! `tools/geo_preprocess.py` as `assets/geo/places.bin` and embedded with `include_bytes!`.
//! License: CC BY 4.0, see `assets/geo/ATTRIBUTION.txt` – the app must show [`ATTRIBUTION`].
//!
//! The binary file is not parsed but read directly (zero-copy): [`Geocoder::new`] only checks
//! the header and the sizes of the sections (microseconds). Places are sorted by 1° cells, a
//! query only searches the cells within [`MAX_DISTANCE_KM`].
//! Without a place nearby the country comes from a 0.1° grid of the country borders (Natural
//! Earth); on the open sea there is `None`.

use anyhow::{bail, Result};

/// Attribution that must appear in the UI (e.g. "Über" dialog or where the place is shown).
pub const ATTRIBUTION: &str = "Places: GeoNames (geonames.org), CC BY 4.0";

/// Largest distance to the nearest place for it to count as the place of the picture.
pub const MAX_DISTANCE_KM: f64 = 50.0;

static DATA: &[u8] = include_bytes!("../assets/geo/places.bin");

const MAGIC: &[u8; 8] = b"MSGEO\x00\x01\x00";
const HEADER_LEN: usize = 32;
const CELL_ROWS: usize = 180;
const CELL_COLS: usize = 360;
const PLACE_LEN: usize = 20;
const RASTER_RES: f64 = 10.0;
const RASTER_ROWS: usize = 1800;
const RASTER_COLS: usize = 3600;
const EARTH_RADIUS_KM: f64 = 6371.0088;
const KM_PER_DEGREE: f64 = EARTH_RADIUS_KM * std::f64::consts::PI / 180.0;

/// Result of a place query. `city` and `region` are empty if only the country is known.
#[derive(Debug, Clone, PartialEq, Eq, Hash, Default)]
pub struct Place {
    /// Place (districts are assigned to their city), German name where usual.
    pub city: String,
    /// State / region / province (GeoNames admin1), German where available.
    pub region: String,
    /// Name of the country, e.g. "Germany", "United States".
    pub country: String,
}

impl Place {
    /// Text to show, e.g. "Berlin, Germany" or only "France".
    pub fn label(&self) -> String {
        if self.city.is_empty() {
            self.country.clone()
        } else if self.country.is_empty() {
            self.city.clone()
        } else {
            format!("{}, {}", self.city, self.country)
        }
    }
}

/// Reverse geocoder on the embedded places. Cheap to create, `Copy + Send + Sync`,
/// all queries only read – one instance can be shared by any number of threads.
#[derive(Debug, Clone, Copy)]
pub struct Geocoder {
    cells: &'static [u8],
    places: &'static [u8],
    admin1: &'static [u8],
    countries: &'static [u8],
    raster_rows: &'static [u8],
    raster_runs: &'static [u8],
    strings: &'static [u8],
}

impl Geocoder {
    /// Opens the embedded places (only checks the header, < 1 ms).
    pub fn new() -> Result<Self> {
        Self::from_bytes(DATA)
    }

    /// Opens places in the format of `tools/geo_preprocess.py`.
    pub fn from_bytes(data: &'static [u8]) -> Result<Self> {
        if data.len() < HEADER_LEN || &data[..8] != MAGIC {
            bail!("The database of places is damaged (unknown format).");
        }
        let header = |i: usize| read_u32(data, 8 + 4 * i).unwrap_or(0) as usize;
        let (n_places, n_admin1, n_countries, strings_len, n_runs) =
            (header(0), header(1), header(2), header(3), header(4));

        let mut rest = &data[HEADER_LEN..];
        let mut take = |len: Option<usize>| -> Result<&'static [u8]> {
            match len {
                Some(len) if len <= rest.len() => {
                    let (head, tail) = rest.split_at(len);
                    rest = tail;
                    Ok(head)
                }
                _ => bail!("The database of places is damaged (section too short)."),
            }
        };
        let cells = take(Some((CELL_ROWS * CELL_COLS + 1) * 4))?;
        let places = take(n_places.checked_mul(PLACE_LEN))?;
        let admin1 = take(n_admin1.checked_mul(4))?;
        let countries = take(n_countries.checked_mul(2))?;
        let raster_rows = take(Some((RASTER_ROWS + 1) * 4))?;
        let raster_runs = take(n_runs.checked_mul(4))?;
        let strings = take(Some(strings_len))?;
        if !rest.is_empty() {
            bail!("The database of places is damaged (unexpected length).");
        }
        Ok(Self { cells, places, admin1, countries, raster_rows, raster_runs, strings })
    }

    /// Number of places in the database.
    pub fn len(&self) -> usize {
        self.places.len() / PLACE_LEN
    }

    pub fn is_empty(&self) -> bool {
        self.places.is_empty()
    }

    /// Nearest place within [`MAX_DISTANCE_KM`]; otherwise only the country (if the coordinate is on
    /// land), otherwise `None`. Invalid coordinates (NaN, outside ±90/±180) → `None`.
    pub fn lookup(&self, lat: f64, lon: f64) -> Option<Place> {
        self.lookup_with_distance(lat, lon).map(|(place, _)| place)
    }

    /// Like [`lookup`](Self::lookup), also returns the distance to the place in km
    /// (`None` as the distance if only the country was found).
    pub fn lookup_with_distance(&self, lat: f64, lon: f64) -> Option<(Place, Option<f64>)> {
        if !valid_coordinate(lat, lon) {
            return None;
        }
        if let Some((index, distance)) = self.nearest(lat, lon, MAX_DISTANCE_KM) {
            if let Some(place) = self.place(index) {
                return Some((place, Some(distance)));
            }
        }
        let country = country_name(self.raster_country(lat, lon)?)?;
        Some((Place { city: String::new(), region: String::new(), country: country.to_owned() }, None))
    }

    /// ISO 3166 code of the country according to the grid of borders (0.1° resolution, imprecise at borders),
    /// independent of places. `None` on the sea.
    pub fn country_code_at(&self, lat: f64, lon: f64) -> Option<&'static str> {
        if !valid_coordinate(lat, lon) {
            return None;
        }
        self.raster_country(lat, lon)
    }

    fn nearest(&self, lat: f64, lon: f64, max_km: f64) -> Option<(usize, f64)> {
        let dlat = max_km / KM_PER_DEGREE;
        let mut best: Option<(usize, f64)> = None;
        for row in cell_row(lat - dlat)..=cell_row(lat + dlat) {
            // Strongest distortion of the longitude within this row (limited to the search radius).
            let band_lo = row as f64 - 90.0;
            let worst_lat = band_lo.abs().max((band_lo + 1.0).abs()).min(lat.abs() + dlat).min(90.0);
            let cos = worst_lat.to_radians().cos();
            let (first_col, col_count) = if cos < 1e-3 {
                (0, CELL_COLS as i64)
            } else {
                let dlon = dlat / cos;
                let lo = (lon - dlon + 180.0).floor() as i64;
                let hi = (lon + dlon + 180.0).floor() as i64;
                (lo, (hi - lo + 1).min(CELL_COLS as i64))
            };
            for step in 0..col_count {
                let col = (first_col + step).rem_euclid(CELL_COLS as i64) as usize;
                let cell = row * CELL_COLS + col;
                let (Some(start), Some(end)) = (read_u32(self.cells, cell * 4), read_u32(self.cells, cell * 4 + 4))
                else {
                    continue;
                };
                for index in start as usize..(end as usize).min(self.len()) {
                    let Some((plat, plon)) = self.coords(index) else { continue };
                    if (plat - lat).abs() > dlat {
                        continue;
                    }
                    let distance = haversine_km(lat, lon, plat, plon);
                    if distance <= max_km && best.is_none_or(|(_, d)| distance < d) {
                        best = Some((index, distance));
                    }
                }
            }
        }
        best
    }

    fn record(&self, index: usize) -> Option<&'static [u8]> {
        self.places.get(index * PLACE_LEN..(index + 1) * PLACE_LEN)
    }

    fn coords(&self, index: usize) -> Option<(f64, f64)> {
        let record = self.record(index)?;
        Some((read_f32(record, 0)? as f64, read_f32(record, 4)? as f64))
    }

    fn place(&self, index: usize) -> Option<Place> {
        let record = self.record(index)?;
        let city = self.string(read_u32(record, 12)?);
        let admin = u16::from_le_bytes([record[16], record[17]]) as usize;
        let region = read_u32(self.admin1, admin * 4).map(|offset| self.string(offset)).unwrap_or("");
        let code = std::str::from_utf8(&record[18..20]).ok()?;
        let country = country_name(code).unwrap_or(code);
        Some(Place { city: city.to_owned(), region: region.to_owned(), country: country.to_owned() })
    }

    fn string(&self, offset: u32) -> &'static str {
        let offset = offset as usize;
        let Some(&len) = self.strings.get(offset) else { return "" };
        self.strings
            .get(offset + 1..offset + 1 + len as usize)
            .and_then(|bytes| std::str::from_utf8(bytes).ok())
            .unwrap_or("")
    }

    fn raster_country(&self, lat: f64, lon: f64) -> Option<&'static str> {
        let row = (((lat + 90.0) * RASTER_RES).floor() as i64).clamp(0, RASTER_ROWS as i64 - 1) as usize;
        let col = (((lon + 180.0) * RASTER_RES).floor() as i64).clamp(0, RASTER_COLS as i64 - 1) as u16;
        let start = read_u32(self.raster_rows, row * 4)? as usize;
        let end = (read_u32(self.raster_rows, row * 4 + 4)? as usize).min(self.raster_runs.len() / 4);
        if start >= end {
            return None;
        }
        let run_col = |run: usize| u16::from_le_bytes([self.raster_runs[run * 4], self.raster_runs[run * 4 + 1]]);
        // Last run of the row with a start column <= col.
        let (mut lo, mut hi) = (start, end);
        while hi - lo > 1 {
            let mid = (lo + hi) / 2;
            if run_col(mid) <= col {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        let country = *self.raster_runs.get(lo * 4 + 2)? as usize;
        if country == 0 {
            return None;
        }
        std::str::from_utf8(self.countries.get(country * 2..country * 2 + 2)?).ok()
    }

    #[cfg(test)]
    fn all_country_codes(&self) -> std::collections::BTreeSet<String> {
        let mut codes: std::collections::BTreeSet<String> = (0..self.len())
            .filter_map(|i| self.record(i).map(|r| String::from_utf8_lossy(&r[18..20]).into_owned()))
            .collect();
        for chunk in self.countries.chunks_exact(2).skip(1) {
            codes.insert(String::from_utf8_lossy(chunk).into_owned());
        }
        codes
    }
}

fn valid_coordinate(lat: f64, lon: f64) -> bool {
    lat.is_finite() && lon.is_finite() && (-90.0..=90.0).contains(&lat) && (-180.0..=180.0).contains(&lon)
}

fn cell_row(lat: f64) -> usize {
    ((lat + 90.0).floor() as i64).clamp(0, CELL_ROWS as i64 - 1) as usize
}

fn read_u32(data: &[u8], offset: usize) -> Option<u32> {
    let bytes = data.get(offset..offset.checked_add(4)?)?;
    Some(u32::from_le_bytes(bytes.try_into().ok()?))
}

fn read_f32(data: &[u8], offset: usize) -> Option<f32> {
    read_u32(data, offset).map(f32::from_bits)
}

/// Great-circle distance in km.
pub fn haversine_km(lat1: f64, lon1: f64, lat2: f64, lon2: f64) -> f64 {
    let (p1, p2) = (lat1.to_radians(), lat2.to_radians());
    let dp = p2 - p1;
    let dl = (lon2 - lon1).to_radians();
    let a = (dp / 2.0).sin().powi(2) + p1.cos() * p2.cos() * (dl / 2.0).sin().powi(2);
    2.0 * EARTH_RADIUS_KM * a.sqrt().min(1.0).asin()
}

/// English name for an ISO 3166-1 alpha-2 code (ignoring case), incl. `XK` (Kosovo).
pub fn country_name(code: &str) -> Option<&'static str> {
    let code = code.trim();
    if code.len() != 2 {
        return None;
    }
    let upper = code.to_ascii_uppercase();
    COUNTRIES
        .binary_search_by(|(c, _)| (*c).cmp(upper.as_str()))
        .ok()
        .map(|index| COUNTRIES[index].1)
}

/// All ISO 3166-1 alpha-2 codes (249) + Kosovo (`XK`), sorted by code.
pub const COUNTRIES: &[(&str, &str)] = &[
    ("AD", "Andorra"),
    ("AE", "United Arab Emirates"),
    ("AF", "Afghanistan"),
    ("AG", "Antigua & Barbuda"),
    ("AI", "Anguilla"),
    ("AL", "Albania"),
    ("AM", "Armenia"),
    ("AO", "Angola"),
    ("AQ", "Antarctica"),
    ("AR", "Argentina"),
    ("AS", "American Samoa"),
    ("AT", "Austria"),
    ("AU", "Australia"),
    ("AW", "Aruba"),
    ("AX", "Åland Islands"),
    ("AZ", "Azerbaijan"),
    ("BA", "Bosnia & Herzegovina"),
    ("BB", "Barbados"),
    ("BD", "Bangladesh"),
    ("BE", "Belgium"),
    ("BF", "Burkina Faso"),
    ("BG", "Bulgaria"),
    ("BH", "Bahrain"),
    ("BI", "Burundi"),
    ("BJ", "Benin"),
    ("BL", "St. Barthélemy"),
    ("BM", "Bermuda"),
    ("BN", "Brunei"),
    ("BO", "Bolivia"),
    ("BQ", "Caribbean Netherlands"),
    ("BR", "Brazil"),
    ("BS", "Bahamas"),
    ("BT", "Bhutan"),
    ("BV", "Bouvet Island"),
    ("BW", "Botswana"),
    ("BY", "Belarus"),
    ("BZ", "Belize"),
    ("CA", "Canada"),
    ("CC", "Cocos (Keeling) Islands"),
    ("CD", "Congo - Kinshasa"),
    ("CF", "Central African Republic"),
    ("CG", "Congo - Brazzaville"),
    ("CH", "Switzerland"),
    ("CI", "Côte d'Ivoire"),
    ("CK", "Cook Islands"),
    ("CL", "Chile"),
    ("CM", "Cameroon"),
    ("CN", "China"),
    ("CO", "Colombia"),
    ("CR", "Costa Rica"),
    ("CU", "Cuba"),
    ("CV", "Cape Verde"),
    ("CW", "Curaçao"),
    ("CX", "Christmas Island"),
    ("CY", "Cyprus"),
    ("CZ", "Czechia"),
    ("DE", "Germany"),
    ("DJ", "Djibouti"),
    ("DK", "Denmark"),
    ("DM", "Dominica"),
    ("DO", "Dominican Republic"),
    ("DZ", "Algeria"),
    ("EC", "Ecuador"),
    ("EE", "Estonia"),
    ("EG", "Egypt"),
    ("EH", "Western Sahara"),
    ("ER", "Eritrea"),
    ("ES", "Spain"),
    ("ET", "Ethiopia"),
    ("FI", "Finland"),
    ("FJ", "Fiji"),
    ("FK", "Falkland Islands"),
    ("FM", "Micronesia"),
    ("FO", "Faroe Islands"),
    ("FR", "France"),
    ("GA", "Gabon"),
    ("GB", "United Kingdom"),
    ("GD", "Grenada"),
    ("GE", "Georgia"),
    ("GF", "French Guiana"),
    ("GG", "Guernsey"),
    ("GH", "Ghana"),
    ("GI", "Gibraltar"),
    ("GL", "Greenland"),
    ("GM", "Gambia"),
    ("GN", "Guinea"),
    ("GP", "Guadeloupe"),
    ("GQ", "Equatorial Guinea"),
    ("GR", "Greece"),
    ("GS", "South Georgia & South Sandwich Islands"),
    ("GT", "Guatemala"),
    ("GU", "Guam"),
    ("GW", "Guinea-Bissau"),
    ("GY", "Guyana"),
    ("HK", "Hong Kong SAR China"),
    ("HM", "Heard & McDonald Islands"),
    ("HN", "Honduras"),
    ("HR", "Croatia"),
    ("HT", "Haiti"),
    ("HU", "Hungary"),
    ("ID", "Indonesia"),
    ("IE", "Ireland"),
    ("IL", "Israel"),
    ("IM", "Isle of Man"),
    ("IN", "India"),
    ("IO", "British Indian Ocean Territory"),
    ("IQ", "Iraq"),
    ("IR", "Iran"),
    ("IS", "Iceland"),
    ("IT", "Italy"),
    ("JE", "Jersey"),
    ("JM", "Jamaica"),
    ("JO", "Jordan"),
    ("JP", "Japan"),
    ("KE", "Kenya"),
    ("KG", "Kyrgyzstan"),
    ("KH", "Cambodia"),
    ("KI", "Kiribati"),
    ("KM", "Comoros"),
    ("KN", "St. Kitts & Nevis"),
    ("KP", "North Korea"),
    ("KR", "South Korea"),
    ("KW", "Kuwait"),
    ("KY", "Cayman Islands"),
    ("KZ", "Kazakhstan"),
    ("LA", "Laos"),
    ("LB", "Lebanon"),
    ("LC", "St. Lucia"),
    ("LI", "Liechtenstein"),
    ("LK", "Sri Lanka"),
    ("LR", "Liberia"),
    ("LS", "Lesotho"),
    ("LT", "Lithuania"),
    ("LU", "Luxembourg"),
    ("LV", "Latvia"),
    ("LY", "Libya"),
    ("MA", "Morocco"),
    ("MC", "Monaco"),
    ("MD", "Moldova"),
    ("ME", "Montenegro"),
    ("MF", "St. Martin"),
    ("MG", "Madagascar"),
    ("MH", "Marshall Islands"),
    ("MK", "North Macedonia"),
    ("ML", "Mali"),
    ("MM", "Myanmar (Burma)"),
    ("MN", "Mongolia"),
    ("MO", "Macao SAR China"),
    ("MP", "Northern Mariana Islands"),
    ("MQ", "Martinique"),
    ("MR", "Mauritania"),
    ("MS", "Montserrat"),
    ("MT", "Malta"),
    ("MU", "Mauritius"),
    ("MV", "Maldives"),
    ("MW", "Malawi"),
    ("MX", "Mexico"),
    ("MY", "Malaysia"),
    ("MZ", "Mozambique"),
    ("NA", "Namibia"),
    ("NC", "New Caledonia"),
    ("NE", "Niger"),
    ("NF", "Norfolk Island"),
    ("NG", "Nigeria"),
    ("NI", "Nicaragua"),
    ("NL", "Netherlands"),
    ("NO", "Norway"),
    ("NP", "Nepal"),
    ("NR", "Nauru"),
    ("NU", "Niue"),
    ("NZ", "New Zealand"),
    ("OM", "Oman"),
    ("PA", "Panama"),
    ("PE", "Peru"),
    ("PF", "French Polynesia"),
    ("PG", "Papua New Guinea"),
    ("PH", "Philippines"),
    ("PK", "Pakistan"),
    ("PL", "Poland"),
    ("PM", "St. Pierre & Miquelon"),
    ("PN", "Pitcairn Islands"),
    ("PR", "Puerto Rico"),
    ("PS", "Palestinian Territories"),
    ("PT", "Portugal"),
    ("PW", "Palau"),
    ("PY", "Paraguay"),
    ("QA", "Qatar"),
    ("RE", "Réunion"),
    ("RO", "Romania"),
    ("RS", "Serbia"),
    ("RU", "Russia"),
    ("RW", "Rwanda"),
    ("SA", "Saudi Arabia"),
    ("SB", "Solomon Islands"),
    ("SC", "Seychelles"),
    ("SD", "Sudan"),
    ("SE", "Sweden"),
    ("SG", "Singapore"),
    ("SH", "St. Helena"),
    ("SI", "Slovenia"),
    ("SJ", "Svalbard & Jan Mayen"),
    ("SK", "Slovakia"),
    ("SL", "Sierra Leone"),
    ("SM", "San Marino"),
    ("SN", "Senegal"),
    ("SO", "Somalia"),
    ("SR", "Suriname"),
    ("SS", "South Sudan"),
    ("ST", "São Tomé & Príncipe"),
    ("SV", "El Salvador"),
    ("SX", "Sint Maarten"),
    ("SY", "Syria"),
    ("SZ", "Eswatini"),
    ("TC", "Turks & Caicos Islands"),
    ("TD", "Chad"),
    ("TF", "French Southern Territories"),
    ("TG", "Togo"),
    ("TH", "Thailand"),
    ("TJ", "Tajikistan"),
    ("TK", "Tokelau"),
    ("TL", "Timor-Leste"),
    ("TM", "Turkmenistan"),
    ("TN", "Tunisia"),
    ("TO", "Tonga"),
    ("TR", "Türkiye"),
    ("TT", "Trinidad & Tobago"),
    ("TV", "Tuvalu"),
    ("TW", "Taiwan"),
    ("TZ", "Tanzania"),
    ("UA", "Ukraine"),
    ("UG", "Uganda"),
    ("UM", "U.S. Outlying Islands"),
    ("US", "United States"),
    ("UY", "Uruguay"),
    ("UZ", "Uzbekistan"),
    ("VA", "Vatican City"),
    ("VC", "St. Vincent & Grenadines"),
    ("VE", "Venezuela"),
    ("VG", "British Virgin Islands"),
    ("VI", "U.S. Virgin Islands"),
    ("VN", "Vietnam"),
    ("VU", "Vanuatu"),
    ("WF", "Wallis & Futuna"),
    ("WS", "Samoa"),
    ("XK", "Kosovo"),
    ("YE", "Yemen"),
    ("YT", "Mayotte"),
    ("ZA", "South Africa"),
    ("ZM", "Zambia"),
    ("ZW", "Zimbabwe"),
];

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Instant;

    fn geocoder() -> Geocoder {
        Geocoder::new().expect("eingebettete Ortsdaten")
    }

    #[test]
    fn country_table_is_complete_and_sorted() {
        assert_eq!(COUNTRIES.len(), 250);
        assert!(COUNTRIES.windows(2).all(|w| w[0].0 < w[1].0));
        assert_eq!(country_name("de"), Some("Germany"));
        assert_eq!(country_name("US"), Some("United States"));
        assert_eq!(country_name("ZZ"), None);
        assert_eq!(country_name(""), None);
        assert_eq!(country_name("DEU"), None);
        assert_eq!(country_name("é"), None);
    }

    #[test]
    fn every_country_in_data_has_a_name() {
        let geo = geocoder();
        let missing: Vec<_> =
            geo.all_country_codes().into_iter().filter(|code| country_name(code).is_none()).collect();
        assert!(missing.is_empty(), "without a name: {missing:?}");
    }

    #[test]
    fn data_is_compact_and_new_is_fast() {
        assert!(DATA.len() < 8 * 1024 * 1024);
        let start = Instant::now();
        let geo = geocoder();
        assert!(start.elapsed().as_millis() < 300);
        assert!(geo.len() > 100_000);
        assert!(!geo.is_empty());
    }

    #[test]
    fn known_places() {
        let geo = geocoder();
        let berlin = geo.lookup(52.52, 13.405).unwrap();
        assert_eq!(berlin.city, "Berlin");
        assert_eq!(berlin.country, "Germany");
        assert_eq!(berlin.label(), "Berlin, Germany");

        let paris = geo.lookup(48.8566, 2.3522).unwrap();
        assert_eq!(paris.city, "Paris");
        assert_eq!(paris.country, "France");
        assert!(!paris.region.is_empty());

        let new_york = geo.lookup(40.7128, -74.0060).unwrap();
        assert!(new_york.city.contains("New York"), "{new_york:?}");
        assert_eq!(new_york.country, "United States");

        let munich = geo.lookup(48.137, 11.575).unwrap();
        assert_eq!(munich.city, "München");
        assert_eq!(munich.region, "Bayern");

        let vienna = geo.lookup(48.2082, 16.3738).unwrap();
        assert_eq!(vienna.city, "Wien");
        assert_eq!(vienna.country, "Austria");

        let tokyo = geo.lookup(35.6895, 139.6917).unwrap();
        assert_eq!(tokyo.country, "Japan");

        let sydney = geo.lookup(-33.8688, 151.2093).unwrap();
        assert_eq!(sydney.country, "Australia");

        // Districts/arrondissements are assigned to their city, German exonyms.
        assert_eq!(geo.lookup(50.0755, 14.4378).unwrap().city, "Prag");
        assert_eq!(geo.lookup(43.2965, 5.3698).unwrap().city, "Marseille");
        assert_eq!(geo.lookup(39.9042, 116.4074).unwrap().city, "Peking");
        let zurich = geo.lookup(47.3769, 8.5417).unwrap();
        assert_eq!((zurich.city.as_str(), zurich.region.as_str()), ("Zürich", "Zürich"));
        // No place in the North Sea, but no country either.
        assert_eq!(geo.lookup(54.5, 7.0), None);
    }

    #[test]
    fn open_sea_is_none() {
        let geo = geocoder();
        assert_eq!(geo.lookup(40.0, -40.0), None); // Atlantik
        assert_eq!(geo.lookup(-40.0, -120.0), None); // South Pacific
        assert_eq!(geo.lookup(0.0, 0.0), None); // Gulf of Guinea
    }

    #[test]
    fn remote_land_gives_country_only() {
        let geo = geocoder();
        // In the middle of the Sahara (Algeria), far away from any place with 1000 inhabitants.
        let place = geo.lookup(24.0, 3.5).unwrap();
        assert_eq!(place.country, "Algeria");
        assert!(place.city.is_empty());
        assert_eq!(place.label(), "Algeria");
        // Greenland ice sheet.
        let place = geo.lookup(75.0, -40.0).unwrap();
        assert_eq!(place.country, "Greenland");
        assert!(place.city.is_empty());
        assert_eq!(geo.country_code_at(75.0, -40.0), Some("GL"));
        assert_eq!(geo.country_code_at(40.0, -40.0), None);
    }

    #[test]
    fn invalid_and_extreme_coordinates() {
        let geo = geocoder();
        assert_eq!(geo.lookup(f64::NAN, 10.0), None);
        assert_eq!(geo.lookup(10.0, f64::INFINITY), None);
        assert_eq!(geo.lookup(91.0, 0.0), None);
        assert_eq!(geo.lookup(0.0, 181.0), None);
        // Poles and the date line must not panic.
        let _ = geo.lookup(90.0, 180.0);
        let _ = geo.lookup(-90.0, -180.0);
        let _ = geo.lookup(89.99, 0.0);
        let _ = geo.lookup(-89.99, 45.0);
    }

    #[test]
    fn search_wraps_around_date_line() {
        let geo = geocoder();
        // Savusavu (Fiji, -16.78 / 179.34) is ~76 km away on the other side of the date line.
        let (index, distance) = geo.nearest(-16.78, -179.95, 100.0).unwrap();
        assert_eq!(geo.place(index).unwrap().country, "Fiji");
        assert!((60.0..90.0).contains(&distance), "{distance}");
        assert!(geo.nearest(-16.78, -179.95, 50.0).is_none());
    }

    #[test]
    fn distance_limit_is_respected() {
        let geo = geocoder();
        match geo.lookup_with_distance(52.52, 13.405) {
            Some((_, Some(distance))) => assert!(distance < 10.0),
            other => panic!("Berlin not found: {other:?}"),
        }
        assert!((haversine_km(52.52, 13.405, 48.8566, 2.3522) - 878.0).abs() < 5.0);
    }

    #[test]
    fn corrupt_data_is_rejected() {
        assert!(Geocoder::from_bytes(b"").is_err());
        assert!(Geocoder::from_bytes(b"MSGEO\x00\x01\x00garbagegarbagegarbagegarbage").is_err());
        assert!(Geocoder::from_bytes(&DATA[..DATA.len() - 1]).is_err());
    }

    #[test]
    fn geocoder_is_shareable() {
        fn assert_send_sync<T: Send + Sync + Copy>() {}
        assert_send_sync::<Geocoder>();
    }

    #[test]
    fn lookups_are_fast() {
        let geo = geocoder();
        let start = Instant::now();
        let mut found = 0;
        let n = 2000;
        for i in 0..n {
            let lat = -60.0 + (i as f64 * 0.0617).rem_euclid(130.0);
            let lon = -180.0 + (i as f64 * 7.31).rem_euclid(360.0);
            found += geo.lookup(lat, lon).is_some() as usize;
        }
        // Debug build: generous limit; for the release measurement see the report.
        let per_lookup = start.elapsed().as_secs_f64() / n as f64;
        assert!(per_lookup < 0.005, "{per_lookup} s pro Abfrage");
        assert!(found > 0);
    }
}
