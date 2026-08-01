use image::{imageops::FilterType, ImageFormat, Rgba, RgbaImage};
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::PathBuf;

// User-uploaded nametag glyphs.
//
// The shipped designs live in the agent JARs as `nametag_assets/<id>.png`. An
// upload cannot go there, so it is stored here and the launch passes its path in
// `-Dtrapgaint.nametag.custom`; the agent reads that file for the reserved id
// `custom` and treats every other id as before.
//
// Any number of uploads can be kept, each in its own directory under
// `TrapGaintNametag/custom/<id>/` with an index listing them in the order they
// were added. The agent still only knows the one reserved id — which upload is
// in play travels as the file path, not as the id — so selecting between them is
// entirely the launcher's business and needs nothing new from the agent.
//
// Uploads are normalized to the same shape as the shipped glyphs before being
// stored. Minecraft's bitmap font provider treats the whole PNG as one glyph,
// squeezes it into the line height and derives the character's advance from its
// opaque extent, so a raw 1126x1397 logo would render as a wildly wide, mostly
// empty character. The original file is kept alongside for the launcher's own
// preview, where the full resolution is worth having.
//
// The editor also offers to cut the backdrop out of an upload first. A logo
// saved on a white sheet would otherwise carry that sheet into the nametag as an
// opaque block, and the sheet's own extent — not the drawing's — would set how
// much room the glyph claims next to the player's name.

/// Reserved icon id the agent understands as "the uploaded glyph".
pub const CUSTOM_NAMETAG_ID: &str = "custom";
/// Prefix of the per-upload ids the launcher selects between: `custom-1`, and so
/// on. Anything carrying it is one of the uploads rather than a shipped design.
pub const CUSTOM_ID_PREFIX: &str = "custom-";
/// Ceiling on stored uploads. High enough not to be felt, low enough that a
/// runaway loop cannot fill the game directory with glyphs.
pub const MAX_CUSTOM_NAMETAGS: usize = 24;

/// Height of the finished glyph, matching the shipped designs.
const CANVAS_HEIGHT: u32 = 64;
/// Rows the artwork itself covers, leaving a row of padding above and below.
const CONTENT_HEIGHT: u32 = 62;
/// Widest the artwork may get. A very wide upload is scaled to fit this instead
/// of to CONTENT_HEIGHT, which bounds the advance the glyph claims in a nametag.
const CONTENT_MAX_WIDTH: u32 = 190;
/// Transparent columns kept either side, as the shipped designs have.
const SIDE_MARGIN: u32 = 2;
/// Alpha at or below this counts as nothing when measuring where the artwork is.
/// Editors routinely export a halo of alpha-1 pixels across the whole canvas —
/// `nametag/carrot.png` has one — and treating those as artwork would crop to the
/// full frame, leaving the real drawing tiny and off-centre inside the glyph.
const ALPHA_FLOOR: u8 = 8;
/// Upload ceiling. The largest shipped source image is under 1 MB.
pub const MAX_UPLOAD_BYTES: usize = 8 * 1024 * 1024;
/// Guards against a decompression bomb: 8 MB of PNG can describe a lot of pixels.
const MAX_UPLOAD_PIXELS: u64 = 40_000_000;
/// Longest edge kept after backdrop removal, before the glyph is derived.
const PREVIEW_MAX_EDGE: u32 = 1600;
/// Border transparency above which the art counts as already cut out.
const CUT_OUT_BORDER_RATIO: f64 = 0.6;
/// Share of the border the backdrop tones have to cover between them.
const DOMINANT_BORDER_RATIO: f64 = 0.5;
/// Tones the backdrop may be made of. A logo photographed on a desk often sits
/// on two — the sheet, and the shadow or surface beside it — and calling only
/// the modal colour the backdrop leaves the other one in as an opaque slab.
const MAX_BACKDROP_TONES: usize = 4;
/// Share of the border a colour needs before it counts as one of those tones,
/// so a handful of stray pixels cannot claim a slot.
const MIN_BACKDROP_TONE_RATIO: f64 = 0.06;
/// Depth of the frame sampled when deciding what the backdrop is. Deeper than
/// the outermost ring, so a one-pixel border line or the compression noise
/// along an edge cannot pass itself off as the sheet.
const BORDER_SAMPLE_DEPTH: u32 = 2;
/// How far from a backdrop tone a pixel may sit and still be erased outright.
/// Wide enough for the banding a screenshot or a slightly uneven sheet shows.
const BACKDROP_TOLERANCE: f64 = 42.0;
/// How much a shaded backdrop may move between neighbouring pixels. A gradient
/// or a soft shadow crawls; an edge in the drawing jumps several times as far.
/// That gap is what lets the fill follow shading without walking into the art.
const GRADIENT_STEP: f64 = 12.0;
/// Ceiling on how far following the shading may drift: the colour has to be one
/// the frame itself contains. A fixed radius cannot do this job — a sheet ramping
/// from white to charcoal has a middle further from both ends than any radius
/// wide enough to be safe — but the frame of such a sheet holds the whole ramp,
/// so the colours it holds are exactly the ones the fill may follow.
const PALETTE_BUCKET_SHIFT: u32 = 4;
/// Radius searched for the artwork colour behind a blended edge pixel.
const EDGE_SEARCH_RADIUS: i64 = 2;
/// Artwork closer than this to the sheet behind it cannot be told apart from it
/// reliably enough to unmix an edge, so those edges are left as they came.
const MIN_UNMIX_SPAN: f64 = 32.0;
/// An edge pixel holding less artwork than this is sheet for all purposes.
const MIN_EDGE_COVERAGE: f64 = 0.04;
/// An edge pixel this close to pure artwork is left alone rather than nudged.
const OPAQUE_EDGE_COVERAGE: f64 = 0.98;
/// A leftover mark this many times smaller than the drawing is dirt on the
/// sheet rather than part of the design.
const SPECK_AREA_DIVISOR: u64 = 400;
/// Unless the marks add up: art made of many small parts is not dirt.
const SPECK_TOTAL_DIVISOR: u64 = 100;

const PNG_MAGIC: &[u8; 8] = b"\x89PNG\r\n\x1a\n";

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CustomNametag {
    /// Selection id for this upload, `custom-<n>`, and the name of the directory
    /// holding its files. Defaulted so the single-upload config that shipped
    /// before uploads were numbered still reads, and is given an id on import.
    #[serde(default)]
    pub id: String,
    /// Display name the user typed, or a generated one.
    pub name: String,
    /// Original upload, kept for the launcher's preview.
    pub source_path: String,
    /// Normalized glyph handed to the agent.
    pub icon_path: String,
    /// Glyph dimensions, so the UI can size a preview honestly.
    pub icon_width: u32,
    pub icon_height: u32,
    pub updated_at: u64,
}

/// The nametag id a selection is launched under.
///
/// Every upload is the reserved `custom` id as far as the agent is concerned;
/// which one it is travels separately, as the glyph's path. Shipped designs pass
/// through untouched.
pub fn agent_nametag_id(selected_id: &str) -> &str {
    if is_custom_selection(selected_id) {
        CUSTOM_NAMETAG_ID
    } else {
        selected_id
    }
}

/// Whether a selection refers to one of the uploads.
pub fn is_custom_selection(selected_id: &str) -> bool {
    selected_id == CUSTOM_NAMETAG_ID || selected_id.starts_with(CUSTOM_ID_PREFIX)
}

/// Crops to the visible artwork and rescales it onto the glyph canvas.
///
/// Resampling runs on premultiplied alpha: on unassociated alpha the filter
/// pulls the colour of fully transparent pixels (usually black) into the edge,
/// which shows up as a dark fringe around the glyph in game.
pub fn normalize_glyph_png(bytes: &[u8]) -> Result<(Vec<u8>, u32, u32), String> {
    let source = decode_upload(bytes)?;
    let (left, top, right, bottom) = visible_bounds(&source)
        .ok_or_else(|| "That image has nothing visible in it.".to_string())?;
    let cropped = image::imageops::crop_imm(&source, left, top, right - left + 1, bottom - top + 1)
        .to_image();

    let scale = f64::min(
        f64::from(CONTENT_HEIGHT) / f64::from(cropped.height()),
        f64::from(CONTENT_MAX_WIDTH) / f64::from(cropped.width()),
    );
    let content_width = scaled_length(cropped.width(), scale);
    let content_height = scaled_length(cropped.height(), scale);
    let resized = resize_rgba(cropped, content_width, content_height);

    let canvas_width = content_width + SIDE_MARGIN * 2;
    let mut canvas = RgbaImage::from_pixel(canvas_width, CANVAS_HEIGHT, Rgba([0, 0, 0, 0]));
    let offset_y = (CANVAS_HEIGHT - content_height.min(CANVAS_HEIGHT)) / 2;
    image::imageops::replace(&mut canvas, &resized, i64::from(SIDE_MARGIN), i64::from(offset_y));

    let png = encode_png(&canvas).map_err(|error| format!("Could not encode the glyph: {}", error))?;
    Ok((png, canvas_width, CANVAS_HEIGHT))
}

/// Checks an upload is a PNG we are willing to process, and decodes it.
fn decode_upload(bytes: &[u8]) -> Result<RgbaImage, String> {
    if bytes.len() < PNG_MAGIC.len() || &bytes[..PNG_MAGIC.len()] != PNG_MAGIC {
        return Err("That file is not a PNG.".to_string());
    }
    if bytes.len() > MAX_UPLOAD_BYTES {
        return Err(format!(
            "That PNG is {} MB; the limit is {} MB.",
            bytes.len() / (1024 * 1024),
            MAX_UPLOAD_BYTES / (1024 * 1024)
        ));
    }

    let decoded = image::load_from_memory_with_format(bytes, ImageFormat::Png)
        .map_err(|error| format!("Could not read that PNG: {}", error))?;
    if u64::from(decoded.width()) * u64::from(decoded.height()) > MAX_UPLOAD_PIXELS {
        return Err("That image has too many pixels to process.".to_string());
    }
    Ok(decoded.to_rgba8())
}

/// Resamples on premultiplied alpha, and skips the filter entirely when the
/// image is already the requested size rather than blurring it for nothing.
fn resize_rgba(image: RgbaImage, width: u32, height: u32) -> RgbaImage {
    if (width, height) == image.dimensions() {
        return image;
    }
    let premultiplied = premultiply(&image);
    let resampled =
        image::imageops::resize(&premultiplied, width, height, FilterType::Lanczos3);
    unpremultiply(&resampled)
}

fn encode_png(image: &RgbaImage) -> Result<Vec<u8>, image::ImageError> {
    let mut png = Vec::new();
    image.write_to(&mut std::io::Cursor::new(&mut png), ImageFormat::Png)?;
    Ok(png)
}

/// An upload made ready for the editor: the PNG to preview and later save,
/// plus whether a backdrop was actually taken out of it.
pub struct PreparedUpload {
    pub png: Vec<u8>,
    pub width: u32,
    pub height: u32,
    pub removed_background: bool,
}

/// Cuts the backdrop out of an upload and bounds it for the trip back to the UI.
///
/// The editor previews and later saves exactly these bytes, so what the user
/// approves in the panel is what becomes their glyph.
pub fn prepare_upload_png(bytes: &[u8]) -> Result<PreparedUpload, String> {
    let source = decode_upload(bytes)?;
    let stripped = strip_backdrop(&source);
    let removed_background = stripped.is_some();
    let image = stripped.unwrap_or(source);

    // Cutting a backdrop out of an opaque photo adds an alpha channel, which can
    // push the re-encoded file past the upload limit the save path enforces. A
    // long edge of PREVIEW_MAX_EDGE is far more than a 64 px glyph or a gallery
    // card needs, and keeps the result comfortably inside that limit.
    let longest = image.width().max(image.height());
    let image = if longest > PREVIEW_MAX_EDGE {
        let scale = f64::from(PREVIEW_MAX_EDGE) / f64::from(longest);
        let width = scaled_length(image.width(), scale);
        let height = scaled_length(image.height(), scale);
        resize_rgba(image, width, height)
    } else {
        image
    };

    let (width, height) = image.dimensions();
    let png = encode_png(&image)
        .map_err(|error| format!("Could not encode the prepared image: {}", error))?;
    Ok(PreparedUpload {
        png,
        width,
        height,
        removed_background,
    })
}

/// Makes the sheet an upload sits on transparent, or None when there is nothing
/// sensible to remove.
///
/// The fill starts at the border and only spreads through neighbours, so a patch
/// of the backdrop colour *inside* the subject — the white of an eye, a gap in a
/// letter that the artwork encloses — is unreachable and survives. A global
/// colour match would punch those out.
///
/// Three things keep it honest on real uploads rather than only on flat fills:
/// the backdrop may be several tones, the fill follows shading as long as the
/// change per pixel stays gentle, and the blended rim left behind is unmixed so
/// the sheet's colour does not survive as a halo around the drawing.
///
/// None means "leave the upload alone", which is the honest answer for art that
/// already has an alpha channel, for a busy photo with no flat border, and for
/// an image that is nothing but backdrop.
pub fn strip_backdrop(image: &RgbaImage) -> Option<RgbaImage> {
    let (width, height) = image.dimensions();
    if width < 3 || height < 3 {
        return None;
    }

    let border = border_pixels(width, height);
    let transparent_border = border
        .iter()
        .filter(|&&(x, y)| image.get_pixel(x, y)[3] <= ALPHA_FLOOR)
        .count();
    // Already cut out: whoever made this art did the work, and second-guessing
    // it would only eat into the drawing.
    if transparent_border as f64 >= border.len() as f64 * CUT_OUT_BORDER_RATIO {
        return None;
    }

    let band = border_band(width, height, BORDER_SAMPLE_DEPTH);
    let backdrop = backdrop_tones(image, &band)?;
    let palette = border_palette(image, &band);
    let mut output = image.clone();
    let mut queue: Vec<(u32, u32, Rgba<u8>)> = Vec::new();
    let mut seen = vec![false; (width as usize) * (height as usize)];

    // A seed has to be one of the tones outright, and it carries that tone as its
    // reference rather than its own colour: seeded with itself, a pixel of the
    // subject running off the edge of the frame would match itself and be erased.
    // Border pixels that are not tones are left for the fill to reach from a
    // neighbour, which is what lets a shaded sheet be followed in from the one
    // edge of it that does match.
    for &(x, y) in &border {
        let pixel = *image.get_pixel(x, y);
        let (tone, distance) = nearest_tone(pixel, &backdrop);
        if pixel[3] > ALPHA_FLOOR && distance > BACKDROP_TOLERANCE {
            continue;
        }
        let index = y as usize * width as usize + x as usize;
        if !seen[index] {
            seen[index] = true;
            queue.push((x, y, tone));
        }
    }

    let mut removed = 0u64;
    while let Some((x, y, previous)) = queue.pop() {
        let pixel = *image.get_pixel(x, y);
        // Something already transparent is part of the backdrop for spreading
        // purposes, but there is nothing to erase. The reference colour carries
        // on through it so a transparent gap does not restart the shading.
        if pixel[3] <= ALPHA_FLOOR {
            push_neighbours(x, y, width, height, previous, &mut seen, &mut queue);
            continue;
        }

        // Either the pixel is one of the tones the border is made of, or it
        // continues a shaded one: a small step from where the fill came from, a
        // colour the frame itself contains, and smooth in every direction, which
        // an edge in the drawing never is.
        let distance = nearest_tone(pixel, &backdrop).1;
        let backdrop_pixel = distance <= BACKDROP_TOLERANCE
            || (colour_distance(pixel, previous) <= GRADIENT_STEP
                && palette.contains(&palette_key(pixel))
                && is_smooth(image, x, y));
        if !backdrop_pixel {
            // Beyond here lies the drawing. What the sheet left blended into its
            // outermost pixels is dealt with afterwards, in one pass over the
            // whole edge, so no pixel's fate depends on the fill's order.
            continue;
        }

        *output.get_pixel_mut(x, y) = Rgba([0, 0, 0, 0]);
        removed += 1;
        push_neighbours(x, y, width, height, pixel, &mut seen, &mut queue);
    }

    // The buffers the fill needed are the largest thing here; the two passes
    // below allocate their own, so let these go first.
    drop(queue);
    drop(seen);

    removed += unmix_edges(image, &mut output);
    removed += drop_specks(&mut output);

    // A frame of backdrop that never reached anything, or an image that is only
    // backdrop, both mean the guess was wrong. Leave the upload as it came.
    let total = u64::from(width) * u64::from(height);
    if removed < total / 100 || total - removed < total / 50 {
        return None;
    }
    Some(output)
}

/// Every pixel on the outermost ring, which is where a backdrop has to show.
fn border_pixels(width: u32, height: u32) -> Vec<(u32, u32)> {
    let mut border = Vec::with_capacity(2 * (width as usize + height as usize));
    for x in 0..width {
        border.push((x, 0));
        border.push((x, height - 1));
    }
    for y in 1..height.saturating_sub(1) {
        border.push((0, y));
        border.push((width - 1, y));
    }
    border
}

/// The frame sampled when working out what the backdrop is: the outer ring plus
/// the rows and columns just inside it, capped so a small image is not read as
/// nothing but frame.
fn border_band(width: u32, height: u32, depth: u32) -> Vec<(u32, u32)> {
    let depth = depth.max(1).min(width.min(height) / 3).max(1);
    let mut band = Vec::new();
    for y in 0..height {
        for x in 0..width {
            let edge = x < depth || y < depth || x + depth >= width || y + depth >= height;
            if edge {
                band.push((x, y));
            }
        }
    }
    band
}

/// The tones the sampled frame is made of, or None when it is too varied to call
/// any of them a backdrop.
///
/// Buckets rather than an average: averaging a red-to-blue gradient border gives
/// a purple that matches neither end, whereas a modal bucket is a colour that is
/// actually present. Several buckets rather than one, because a sheet with a
/// shadow down one side is two tones and erasing only the more common of them
/// leaves the other behind as a slab.
fn backdrop_tones(image: &RgbaImage, samples: &[(u32, u32)]) -> Option<Vec<Rgba<u8>>> {
    let mut buckets: std::collections::HashMap<(u8, u8, u8), (u64, [u64; 3])> =
        std::collections::HashMap::new();
    let mut counted = 0u64;

    for &(x, y) in samples {
        let pixel = image.get_pixel(x, y);
        if pixel[3] <= ALPHA_FLOOR {
            continue;
        }
        counted += 1;
        let entry = buckets.entry(palette_key(*pixel)).or_insert((0, [0, 0, 0]));
        entry.0 += 1;
        for channel in 0..3 {
            entry.1[channel] += u64::from(pixel[channel]);
        }
    }

    if counted == 0 {
        return None;
    }
    // Sorted by share, then by colour, so the same upload always yields the same
    // tones however the map happens to be laid out.
    let mut ranked: Vec<((u8, u8, u8), u64, [u64; 3])> = buckets
        .into_iter()
        .map(|(key, (count, sums))| (key, count, sums))
        .collect();
    ranked.sort_unstable_by(|a, b| b.1.cmp(&a.1).then(a.0.cmp(&b.0)));

    let floor = ((counted as f64 * MIN_BACKDROP_TONE_RATIO).ceil() as u64).max(1);
    let mut tones = Vec::new();
    let mut covered = 0u64;
    for (_, count, sums) in ranked {
        if tones.len() >= MAX_BACKDROP_TONES || count < floor {
            break;
        }
        covered += count;
        tones.push(Rgba([
            (sums[0] / count) as u8,
            (sums[1] / count) as u8,
            (sums[2] / count) as u8,
            255,
        ]));
    }

    // A border split across many colours is a photograph bleeding off the edge,
    // not a sheet the artwork was placed on.
    if (covered as f64) < counted as f64 * DOMINANT_BORDER_RATIO {
        return None;
    }
    Some(tones)
}

/// The bucket a colour falls in. Coarse on purpose: the buckets are what makes a
/// scanned or compressed backdrop read as a handful of tones rather than hundreds.
fn palette_key(pixel: Rgba<u8>) -> (u8, u8, u8) {
    (
        pixel[0] >> PALETTE_BUCKET_SHIFT,
        pixel[1] >> PALETTE_BUCKET_SHIFT,
        pixel[2] >> PALETTE_BUCKET_SHIFT,
    )
}

/// Every colour the sampled frame contains, however rare.
///
/// Unlike the tones, this is not about what the backdrop mostly is — it is the
/// bound on where following its shading may end up. A gradient sheet puts its
/// entire ramp on the frame, because the frame includes the columns down both
/// sides, so the ramp is in here and the fill can walk the whole of it. A colour
/// that appears nowhere on the frame is not the sheet, and the fill stops there
/// however gently it was reached.
fn border_palette(
    image: &RgbaImage,
    samples: &[(u32, u32)],
) -> std::collections::HashSet<(u8, u8, u8)> {
    let mut palette = std::collections::HashSet::new();
    for &(x, y) in samples {
        let pixel = *image.get_pixel(x, y);
        if pixel[3] > ALPHA_FLOOR {
            palette.insert(palette_key(pixel));
        }
    }
    palette
}

/// The backdrop tone a pixel is closest to, and how far off it is.
fn nearest_tone(pixel: Rgba<u8>, tones: &[Rgba<u8>]) -> (Rgba<u8>, f64) {
    let mut best = (Rgba([0, 0, 0, 255]), f64::MAX);
    for &tone in tones {
        let distance = colour_distance(pixel, tone);
        if distance < best.1 {
            best = (tone, distance);
        }
    }
    best
}

/// Whether a pixel sits in a smoothly changing patch rather than on an edge.
///
/// This is what separates shading from artwork. A gradient or a soft shadow
/// changes gently in every direction; the rim of a drawing is gentle *along* the
/// outline and steep across it, and without this check the fill would creep
/// sideways along that rim and bite into the art.
fn is_smooth(image: &RgbaImage, x: u32, y: u32) -> bool {
    let pixel = *image.get_pixel(x, y);
    let (list, count) = neighbours(x, y, image.width(), image.height());
    for &(nx, ny) in &list[..count] {
        let neighbour = *image.get_pixel(nx, ny);
        if neighbour[3] <= ALPHA_FLOOR {
            continue;
        }
        if colour_distance(pixel, neighbour) > GRADIENT_STEP {
            return false;
        }
    }
    true
}

/// The four pixels sharing an edge with this one, as a fixed array plus how many
/// of it are in frame. Returned by value because this is called once per pixel
/// and an allocation per call would dominate the fill.
fn neighbours(x: u32, y: u32, width: u32, height: u32) -> ([(u32, u32); 4], usize) {
    let mut list = [(0u32, 0u32); 4];
    let mut count = 0;
    if x > 0 {
        list[count] = (x - 1, y);
        count += 1;
    }
    if x + 1 < width {
        list[count] = (x + 1, y);
        count += 1;
    }
    if y > 0 {
        list[count] = (x, y - 1);
        count += 1;
    }
    if y + 1 < height {
        list[count] = (x, y + 1);
        count += 1;
    }
    (list, count)
}

fn push_neighbours(
    x: u32,
    y: u32,
    width: u32,
    height: u32,
    reference: Rgba<u8>,
    seen: &mut [bool],
    queue: &mut Vec<(u32, u32, Rgba<u8>)>,
) {
    let (list, count) = neighbours(x, y, width, height);
    for &(nx, ny) in &list[..count] {
        let index = ny as usize * width as usize + nx as usize;
        if !seen[index] {
            seen[index] = true;
            queue.push((nx, ny, reference));
        }
    }
}

/// Euclidean distance in RGB. Crude next to a perceptual space, but a flat
/// backdrop only has to be told apart from the drawing on top of it.
fn colour_distance(a: Rgba<u8>, b: Rgba<u8>) -> f64 {
    let mut sum = 0.0;
    for channel in 0..3 {
        let difference = f64::from(a[channel]) - f64::from(b[channel]);
        sum += difference * difference;
    }
    sum.sqrt()
}

/// Takes the sheet's colour back out of the pixels it was blended into, and
/// returns how many of them turned out to be sheet outright.
///
/// A photographed or antialiased outline is a mix of the drawing and the sheet
/// behind it. Erasing only what matched the sheet leaves that mix opaque, which
/// on a nametag reads as a pale outline traced around the artwork — most obvious
/// where the game's background is dark. Each edge pixel is a blend of two
/// colours we know, the sheet beside it and the artwork behind it, so how much
/// of it is artwork follows from how far it has travelled between the two; that
/// share becomes its alpha, and dividing the sheet back out leaves the drawing's
/// own colour.
///
/// Every decision reads the untouched source and is applied afterwards, so a
/// pixel's result never depends on which of its neighbours was handled first.
fn unmix_edges(source: &RgbaImage, output: &mut RgbaImage) -> u64 {
    let (width, height) = source.dimensions();
    let mut edits: Vec<(u32, u32, Rgba<u8>)> = Vec::new();
    let mut cleared = 0u64;

    for y in 0..height {
        for x in 0..width {
            if !is_blended_edge(source, output, x, y) {
                continue;
            }
            let pixel = *source.get_pixel(x, y);
            let sheet = match erased_neighbour_colour(source, output, x, y) {
                Some(colour) => colour,
                None => continue,
            };
            // Without a pixel of plain artwork nearby there is no second colour
            // to unmix against, and guessing one would only tint the edge.
            let artwork = match interior_artwork_colour(source, output, x, y) {
                Some(colour) => colour,
                None => continue,
            };
            let span = colour_distance(artwork, sheet);
            if span < MIN_UNMIX_SPAN {
                continue;
            }

            let coverage = (colour_distance(pixel, sheet) / span).min(1.0);
            if coverage >= OPAQUE_EDGE_COVERAGE {
                // A hard-edged drawing: its outermost pixels are the drawing,
                // not a blend, and thinning them would only soften the glyph.
                continue;
            }
            if coverage <= MIN_EDGE_COVERAGE {
                edits.push((x, y, Rgba([0, 0, 0, 0])));
                cleared += 1;
                continue;
            }

            let mut unmixed = Rgba([0, 0, 0, (f64::from(pixel[3]) * coverage).round() as u8]);
            for channel in 0..3 {
                let observed = f64::from(pixel[channel]);
                let from_sheet = (1.0 - coverage) * f64::from(sheet[channel]);
                unmixed[channel] = ((observed - from_sheet) / coverage).clamp(0.0, 255.0) as u8;
            }
            edits.push((x, y, unmixed));
        }
    }

    for (x, y, pixel) in edits {
        *output.get_pixel_mut(x, y) = pixel;
    }
    cleared
}

/// Whether the fill kept this pixel but erased something touching it, which is
/// where the sheet and the drawing meet.
fn is_blended_edge(source: &RgbaImage, output: &RgbaImage, x: u32, y: u32) -> bool {
    if output.get_pixel(x, y)[3] <= ALPHA_FLOOR {
        return false;
    }
    let (list, count) = neighbours(x, y, source.width(), source.height());
    list[..count]
        .iter()
        .any(|&(nx, ny)| was_erased(source, output, nx, ny))
}

/// Whether the fill erased this pixel, as opposed to it arriving transparent.
fn was_erased(source: &RgbaImage, output: &RgbaImage, x: u32, y: u32) -> bool {
    output.get_pixel(x, y)[3] == 0 && source.get_pixel(x, y)[3] > ALPHA_FLOOR
}

/// The sheet colour beside an edge pixel, averaged over the erased neighbours it
/// touches. Taken locally rather than from the tone list so a shaded or two-tone
/// backdrop is unmixed with the shade that was actually there.
fn erased_neighbour_colour(
    source: &RgbaImage,
    output: &RgbaImage,
    x: u32,
    y: u32,
) -> Option<Rgba<u8>> {
    let mut sums = [0u32; 3];
    let mut count = 0u32;
    let (list, neighbour_count) = neighbours(x, y, source.width(), source.height());
    for &(nx, ny) in &list[..neighbour_count] {
        if !was_erased(source, output, nx, ny) {
            continue;
        }
        let pixel = source.get_pixel(nx, ny);
        for channel in 0..3 {
            sums[channel] += u32::from(pixel[channel]);
        }
        count += 1;
    }
    if count == 0 {
        return None;
    }
    Some(Rgba([
        (sums[0] / count) as u8,
        (sums[1] / count) as u8,
        (sums[2] / count) as u8,
        255,
    ]))
}

/// The nearest pixel that is artwork and is not itself against the sheet, so its
/// colour is the drawing's own rather than another blend of the two.
fn interior_artwork_colour(
    source: &RgbaImage,
    output: &RgbaImage,
    x: u32,
    y: u32,
) -> Option<Rgba<u8>> {
    let (width, height) = source.dimensions();
    let mut best: Option<(i64, Rgba<u8>)> = None;
    for dy in -EDGE_SEARCH_RADIUS..=EDGE_SEARCH_RADIUS {
        for dx in -EDGE_SEARCH_RADIUS..=EDGE_SEARCH_RADIUS {
            let nx = i64::from(x) + dx;
            let ny = i64::from(y) + dy;
            if (dx == 0 && dy == 0)
                || nx < 0
                || ny < 0
                || nx >= i64::from(width)
                || ny >= i64::from(height)
            {
                continue;
            }
            let (nx, ny) = (nx as u32, ny as u32);
            if output.get_pixel(nx, ny)[3] <= ALPHA_FLOOR
                || is_blended_edge(source, output, nx, ny)
            {
                continue;
            }
            let reach = dx * dx + dy * dy;
            if best.map_or(true, |(previous, _)| reach < previous) {
                best = Some((reach, *source.get_pixel(nx, ny)));
            }
        }
    }
    best.map(|(_, colour)| colour)
}

/// One run of pixels that are visible and touching, with the box it occupies.
#[derive(Clone, Copy)]
struct Part {
    area: u64,
    left: u32,
    top: u32,
    right: u32,
    bottom: u32,
}

impl Part {
    fn inside(&self, other: &Part) -> bool {
        self.left >= other.left
            && self.top >= other.top
            && self.right <= other.right
            && self.bottom <= other.bottom
    }
}

/// Erases the specks the fill left standing: dirt on the sheet, a pen mark, the
/// corner of whatever else was in shot.
///
/// They cost far more than their size suggests, because the glyph is cropped to
/// everything still visible — one speck in a corner and the drawing is scaled
/// down to leave room for it. Only marks outside the drawing's own box are
/// candidates, since anything within it cannot move the crop, and a hole the art
/// encloses is part of the design however small it is.
fn drop_specks(image: &mut RgbaImage) -> u64 {
    let (width, height) = image.dimensions();
    let total = (width as usize) * (height as usize);
    let mut labels = vec![u32::MAX; total];
    let mut parts: Vec<Part> = Vec::new();
    let mut stack: Vec<(u32, u32)> = Vec::new();

    for start in 0..total {
        let (sx, sy) = ((start % width as usize) as u32, (start / width as usize) as u32);
        if labels[start] != u32::MAX || image.get_pixel(sx, sy)[3] <= ALPHA_FLOOR {
            continue;
        }
        let label = parts.len() as u32;
        let mut part = Part {
            area: 0,
            left: sx,
            top: sy,
            right: sx,
            bottom: sy,
        };
        labels[start] = label;
        stack.push((sx, sy));
        while let Some((x, y)) = stack.pop() {
            part.area += 1;
            part.left = part.left.min(x);
            part.top = part.top.min(y);
            part.right = part.right.max(x);
            part.bottom = part.bottom.max(y);
            // Diagonally touching counts as touching: a broken outline is one
            // mark, and joining generously is what keeps this from mistaking a
            // piece of the design for dirt.
            for dy in -1i64..=1 {
                for dx in -1i64..=1 {
                    let nx = i64::from(x) + dx;
                    let ny = i64::from(y) + dy;
                    if nx < 0 || ny < 0 || nx >= i64::from(width) || ny >= i64::from(height) {
                        continue;
                    }
                    let (nx, ny) = (nx as u32, ny as u32);
                    let index = ny as usize * width as usize + nx as usize;
                    if labels[index] != u32::MAX || image.get_pixel(nx, ny)[3] <= ALPHA_FLOOR {
                        continue;
                    }
                    labels[index] = label;
                    stack.push((nx, ny));
                }
            }
        }
        parts.push(part);
    }

    let main = match parts
        .iter()
        .enumerate()
        .max_by_key(|(_, part)| part.area)
        .map(|(index, part)| (index, *part))
    {
        Some(main) => main,
        None => return 0,
    };
    // Art made of many equal parts has no drawing to be small next to, so the
    // threshold collapses to nothing and every part is safe.
    let threshold = main.1.area / SPECK_AREA_DIVISOR;
    if threshold == 0 {
        return 0;
    }

    let visible: u64 = parts.iter().map(|part| part.area).sum();
    let mut doomed = vec![false; parts.len()];
    let mut dropped = 0u64;
    for (index, part) in parts.iter().enumerate() {
        if index == main.0 || part.area > threshold || part.inside(&main.1) {
            continue;
        }
        doomed[index] = true;
        dropped += part.area;
    }
    // Once the small marks add up they are not dirt: a halftone, a scatter of
    // stars, a word set in tiny type. Leave all of it alone rather than pick.
    if dropped == 0 || dropped > visible / SPECK_TOTAL_DIVISOR {
        return 0;
    }

    for index in 0..total {
        let label = labels[index];
        if label == u32::MAX || !doomed[label as usize] {
            continue;
        }
        let (x, y) = ((index % width as usize) as u32, (index / width as usize) as u32);
        *image.get_pixel_mut(x, y) = Rgba([0, 0, 0, 0]);
    }
    dropped
}

/// Bounding box of every pixel visible enough to count as artwork.
fn visible_bounds(image: &RgbaImage) -> Option<(u32, u32, u32, u32)> {
    let mut bounds: Option<(u32, u32, u32, u32)> = None;
    for (x, y, pixel) in image.enumerate_pixels() {
        if pixel[3] <= ALPHA_FLOOR {
            continue;
        }
        bounds = Some(match bounds {
            None => (x, y, x, y),
            Some((left, top, right, bottom)) => {
                (left.min(x), top.min(y), right.max(x), bottom.max(y))
            }
        });
    }
    bounds
}

/// Never scales a dimension away entirely, and never enlarges a small upload.
fn scaled_length(length: u32, scale: f64) -> u32 {
    if scale >= 1.0 {
        return length;
    }
    ((f64::from(length) * scale).round() as u32).max(1)
}

fn premultiply(image: &RgbaImage) -> RgbaImage {
    let mut output = image.clone();
    for pixel in output.pixels_mut() {
        let alpha = u32::from(pixel[3]);
        for channel in 0..3 {
            pixel[channel] = ((u32::from(pixel[channel]) * alpha + 127) / 255) as u8;
        }
    }
    output
}

fn unpremultiply(image: &RgbaImage) -> RgbaImage {
    let mut output = image.clone();
    for pixel in output.pixels_mut() {
        let alpha = u32::from(pixel[3]);
        if alpha == 0 {
            *pixel = Rgba([0, 0, 0, 0]);
            continue;
        }
        for channel in 0..3 {
            // Lanczos overshoot can leave a channel above its own alpha, which
            // is not a representable colour once divided back out.
            let value = (u32::from(pixel[channel]) * 255 + alpha / 2) / alpha;
            pixel[channel] = value.min(255) as u8;
        }
    }
    output
}

/// Keeps a typed label to something a card title can hold.
fn clamp_name(name: &str) -> String {
    name.trim().chars().take(32).collect()
}

fn now_secs() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

impl super::MinecraftLauncher {
    fn custom_nametag_dir(&self) -> PathBuf {
        self.game_dir.join("TrapGaintNametag").join("custom")
    }

    fn custom_nametag_index_path(&self) -> PathBuf {
        self.custom_nametag_dir().join("customs.json")
    }

    /// The glyph file for a selection, or None when nothing usable is stored.
    ///
    /// The bare reserved id resolves to the first upload: a selection saved by a
    /// launcher that only had one still points somewhere sensible.
    pub fn custom_nametag_icon_path(&self, selected_id: &str) -> Option<PathBuf> {
        let stored = self.list_custom_nametags().ok()?;
        let wanted = selected_id.trim();
        let record = if wanted == CUSTOM_NAMETAG_ID {
            stored.first()
        } else {
            stored.iter().find(|entry| entry.id == wanted)
        }?;
        let path = PathBuf::from(&record.icon_path);
        if path.is_file() {
            Some(path)
        } else {
            None
        }
    }

    /// Every stored upload, in the order they were added.
    ///
    /// Entries whose glyph has gone missing are left out rather than repaired, so
    /// the gallery never offers a card that cannot render. The list is not
    /// rewritten to match: a glyph missing because the game directory is on a
    /// volume that is not mounted yet should come back when it is.
    pub fn list_custom_nametags(&self) -> Result<Vec<CustomNametag>, String> {
        let index_path = self.custom_nametag_index_path();
        if !index_path.is_file() {
            return self.import_legacy_custom_nametag();
        }
        let content = fs::read_to_string(&index_path)
            .map_err(|error| format!("Failed to read custom nametag index: {}", error))?;
        let stored: Vec<CustomNametag> = match serde_json::from_str(&content) {
            Ok(stored) => stored,
            Err(error) => {
                println!("[Nametag] Ignoring unreadable custom nametag index: {}", error);
                return Ok(Vec::new());
            }
        };
        let mut stored: Vec<CustomNametag> = stored
            .into_iter()
            .filter(|entry| !entry.id.is_empty() && PathBuf::from(&entry.icon_path).is_file())
            .collect();
        // An entry written by an older launcher can have no name at all, which
        // leaves two cards reading alike. Repaired on the way out and written
        // back, so it is done once rather than on every read — and a directory
        // that cannot be written to only costs that, not the list itself.
        if ensure_unique_names(&mut stored) {
            if let Err(error) = self.write_custom_nametag_index(&stored) {
                println!("[Nametag] Could not store the repaired nametag names: {}", error);
            }
        }
        Ok(stored)
    }

    /// Adds an upload, or replaces the image and name of one already stored.
    ///
    /// `id` of None adds; otherwise it edits that entry. `png_bytes` of None
    /// relabels an entry without touching its files — the editor holds the record
    /// but not the glyph bytes, so a rename cannot be done as a re-save.
    pub fn save_custom_nametag(
        &self,
        id: Option<&str>,
        name: &str,
        png_bytes: Option<&[u8]>,
    ) -> Result<CustomNametag, String> {
        let mut stored = self.list_custom_nametags()?;
        let existing = id.and_then(|id| stored.iter().position(|entry| entry.id == id));
        if let Some(id) = id {
            if existing.is_none() {
                return Err(format!("There is no uploaded nametag {} to edit.", id));
            }
        }
        if existing.is_none() && stored.len() >= MAX_CUSTOM_NAMETAGS {
            return Err(format!(
                "You already have {} uploaded nametags; remove one before adding another.",
                MAX_CUSTOM_NAMETAGS
            ));
        }

        let record = match (existing, png_bytes) {
            // Relabel: the entry keeps its files and its place in the list.
            (Some(index), None) => {
                let mut record = stored[index].clone();
                record.name = resolve_custom_name(name, &stored, Some(&record.id))?;
                record.updated_at = now_secs();
                stored[index] = record.clone();
                record
            }
            (existing, Some(png_bytes)) => {
                let glyph = normalize_glyph_png(png_bytes)?;
                // The same picture stored twice puts two cards on the page that
                // cannot be told apart, so the second one is refused. Replacing
                // an entry with the image it already has is not a duplicate.
                let editing_id = existing.map(|index| stored[index].id.clone());
                if let Some(clash) = stored.iter().find(|entry| {
                    Some(&entry.id) != editing_id.as_ref() && stores_glyph(entry, &glyph.0)
                }) {
                    return Err(format!(
                        "You already have that image saved as {}.",
                        if clash.name.trim().is_empty() {
                            "another nametag".to_string()
                        } else {
                            format!("\"{}\"", clash.name)
                        }
                    ));
                }

                let entry_id = match existing {
                    Some(index) => stored[index].id.clone(),
                    None => next_custom_nametag_id(&stored),
                };
                let resolved = resolve_custom_name(name, &stored, Some(&entry_id))?;
                let record = self.write_custom_nametag_files(&entry_id, png_bytes, glyph, resolved)?;
                match existing {
                    Some(index) => stored[index] = record.clone(),
                    None => stored.push(record.clone()),
                }
                record
            }
            (None, None) => return Err("Choose a PNG first.".to_string()),
        };

        self.write_custom_nametag_index(&stored)?;
        Ok(record)
    }

    /// Writes an entry's own directory: the original for previews and the
    /// normalized glyph for the game.
    fn write_custom_nametag_files(
        &self,
        id: &str,
        png_bytes: &[u8],
        glyph: (Vec<u8>, u32, u32),
        name: String,
    ) -> Result<CustomNametag, String> {
        let (glyph, icon_width, icon_height) = glyph;

        let dir = self.custom_nametag_dir().join(id);
        fs::create_dir_all(&dir)
            .map_err(|error| format!("Failed to create custom nametag directory: {}", error))?;

        let source_path = dir.join("source.png");
        let icon_path = dir.join("icon.png");
        fs::write(&source_path, png_bytes)
            .map_err(|error| format!("Failed to save the uploaded image: {}", error))?;
        fs::write(&icon_path, &glyph)
            .map_err(|error| format!("Failed to save the nametag glyph: {}", error))?;

        println!(
            "[Nametag] Saved custom glyph {} at {}x{} ({} bytes) from a {} byte upload",
            id,
            icon_width,
            icon_height,
            glyph.len(),
            png_bytes.len()
        );
        Ok(CustomNametag {
            id: id.to_string(),
            name,
            source_path: source_path.to_string_lossy().to_string(),
            icon_path: icon_path.to_string_lossy().to_string(),
            icon_width,
            icon_height,
            updated_at: now_secs(),
        })
    }

    fn write_custom_nametag_index(&self, stored: &[CustomNametag]) -> Result<(), String> {
        let dir = self.custom_nametag_dir();
        fs::create_dir_all(&dir)
            .map_err(|error| format!("Failed to create custom nametag directory: {}", error))?;
        let serialized = serde_json::to_string_pretty(stored)
            .map_err(|error| format!("Failed to serialize custom nametags: {}", error))?;
        fs::write(self.custom_nametag_index_path(), serialized)
            .map_err(|error| format!("Failed to write custom nametag index: {}", error))
    }

    /// Takes the single upload an earlier launcher stored into the numbered
    /// layout, so upgrading does not silently lose someone's glyph.
    fn import_legacy_custom_nametag(&self) -> Result<Vec<CustomNametag>, String> {
        let dir = self.custom_nametag_dir();
        let legacy_config = dir.join("custom.json");
        if !legacy_config.is_file() {
            return Ok(Vec::new());
        }

        let imported = fs::read_to_string(&legacy_config)
            .ok()
            .and_then(|content| serde_json::from_str::<CustomNametag>(&content).ok())
            .filter(|record| PathBuf::from(&record.icon_path).is_file())
            .and_then(|record| {
                let id = format!("{}1", CUSTOM_ID_PREFIX);
                let entry_dir = dir.join(&id);
                fs::create_dir_all(&entry_dir).ok()?;
                let icon_path = move_into(&record.icon_path, &entry_dir.join("icon.png"))?;
                // A missing original only costs the preview its full resolution,
                // so the glyph is what decides whether the import happened.
                let source_path = move_into(&record.source_path, &entry_dir.join("source.png"))
                    .unwrap_or_else(|| icon_path.clone());
                Some(CustomNametag {
                    id,
                    icon_path,
                    source_path,
                    ..record
                })
            });

        let mut stored: Vec<CustomNametag> = imported.into_iter().collect();
        // The old layout never asked for a name, and a nameless card cannot be
        // told from the next one, so the import gives it one.
        ensure_unique_names(&mut stored);
        self.write_custom_nametag_index(&stored)?;
        if let Err(error) = fs::remove_file(&legacy_config) {
            // Leaving it behind is harmless — the index now exists, so this path
            // is not taken again — but it would be read as a stale duplicate if
            // the index were ever removed by hand.
            println!("[Nametag] Kept the old custom nametag config: {}", error);
        }
        if !stored.is_empty() {
            println!("[Nametag] Imported the previously uploaded glyph as {}", stored[0].id);
        }
        Ok(stored)
    }

    /// Removes an upload and its files. Removing what is not there is not an
    /// error: the gallery may be acting on a list a moment out of date.
    pub fn delete_custom_nametag(&self, id: &str) -> Result<(), String> {
        let mut stored = self.list_custom_nametags()?;
        stored.retain(|entry| entry.id != id);
        self.write_custom_nametag_index(&stored)?;

        let entry_dir = self.custom_nametag_dir().join(id);
        // Only ever a directory this module made, named `custom-<n>`, never a
        // path from the record itself.
        if id.starts_with(CUSTOM_ID_PREFIX) && entry_dir.is_dir() {
            if let Err(error) = fs::remove_dir_all(&entry_dir) {
                return Err(format!("Failed to remove {}: {}", id, error));
            }
        }
        Ok(())
    }
}

/// The name an entry ends up with: what was typed, or `Custom <n>` when that is
/// nothing. With several uploads on the page an unnamed card cannot be told from
/// the one beside it, so every entry gets something to show.
///
/// A name another entry already shows is refused rather than quietly numbered:
/// the user typed it, and changing it behind their back is how two cards came to
/// read alike in the first place.
fn resolve_custom_name(
    name: &str,
    stored: &[CustomNametag],
    editing: Option<&str>,
) -> Result<String, String> {
    let taken: Vec<&str> = stored
        .iter()
        .filter(|entry| Some(entry.id.as_str()) != editing)
        .map(|entry| entry.name.as_str())
        .collect();
    let name = clamp_name(name);
    if !name.is_empty() {
        if taken.contains(&name.as_str()) {
            return Err(format!("You already have a nametag called \"{}\".", name));
        }
        return Ok(name);
    }
    Ok((1..)
        .map(|n| format!("Custom {}", n))
        .find(|candidate| !taken.contains(&candidate.as_str()))
        .unwrap_or_else(|| "Custom".to_string()))
}

/// Whether an entry's stored glyph is byte for byte the one just normalized.
/// The normalizer is deterministic, so the same upload always lands here as the
/// same bytes; a different picture that happens to match is not possible.
fn stores_glyph(entry: &CustomNametag, glyph: &[u8]) -> bool {
    fs::read(&entry.icon_path).map(|stored| stored == glyph).unwrap_or(false)
}

/// Gives every entry a name no other entry shows, so no two cards read alike.
/// Blank names come from the single-upload layout, which never asked for one;
/// two entries sharing a name can only come from an index another version wrote.
/// Entries that have a name of their own are settled first and keep it, so it is
/// the nameless ones that get numbered around them.
/// Returns whether anything changed, which is when the index needs rewriting.
fn ensure_unique_names(stored: &mut [CustomNametag]) -> bool {
    let mut taken: Vec<String> = Vec::with_capacity(stored.len());
    let mut nameless: Vec<usize> = Vec::new();
    let mut changed = false;
    for index in 0..stored.len() {
        let name = clamp_name(&stored[index].name);
        if name.is_empty() || taken.contains(&name) {
            nameless.push(index);
            continue;
        }
        if stored[index].name != name {
            stored[index].name = name.clone();
            changed = true;
        }
        taken.push(name);
    }
    for index in nameless {
        let settled = (1..)
            .map(|n| format!("Custom {}", n))
            .find(|candidate| !taken.contains(candidate))
            .unwrap_or_else(|| "Custom".to_string());
        if stored[index].name != settled {
            stored[index].name = settled.clone();
            changed = true;
        }
        taken.push(settled);
    }
    changed
}

/// The next free `custom-<n>` id. Numbered from the highest in use rather than
/// from the count, so removing an entry cannot hand its number to a new upload
/// while the old directory is still on disk.
fn next_custom_nametag_id(stored: &[CustomNametag]) -> String {
    let highest = stored
        .iter()
        .filter_map(|entry| entry.id.strip_prefix(CUSTOM_ID_PREFIX))
        .filter_map(|suffix| suffix.parse::<u32>().ok())
        .max()
        .unwrap_or(0);
    format!("{}{}", CUSTOM_ID_PREFIX, highest + 1)
}

/// Moves a stored file to its new home, falling back to a copy across volumes.
/// Returns the path it ended up at, or None when there was nothing to move.
fn move_into(from: &str, to: &PathBuf) -> Option<String> {
    let from = PathBuf::from(from);
    if !from.is_file() {
        return None;
    }
    if from == *to {
        return Some(to.to_string_lossy().to_string());
    }
    if fs::rename(&from, to).is_err() {
        fs::copy(&from, to).ok()?;
        let _ = fs::remove_file(&from);
    }
    Some(to.to_string_lossy().to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A launcher pointed at a throwaway game directory. The struct is built by
    /// hand rather than through `new()`, which would find the real one.
    struct TempLauncher {
        launcher: super::super::MinecraftLauncher,
        dir: PathBuf,
    }

    impl Drop for TempLauncher {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.dir);
        }
    }

    fn temp_launcher(label: &str) -> TempLauncher {
        static NEXT: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);
        let unique = NEXT.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "trapgaint-nametag-{}-{}-{}",
            label,
            std::process::id(),
            unique
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).expect("temp game dir");
        TempLauncher {
            launcher: super::super::MinecraftLauncher {
                game_dir: dir.clone(),
                versions_dir: dir.join("versions"),
                libraries_dir: dir.join("libraries"),
                assets_dir: dir.join("assets"),
                natives_dir: dir.join("natives"),
                state: super::super::state::StateManager::new(&dir),
                java_manager: super::super::java_manager::JavaManager::new(&dir),
            },
            dir,
        }
    }

    /// A small square of one colour on a white sheet — enough to normalize.
    fn upload_of(colour: Rgba<u8>) -> Vec<u8> {
        png_of(64, 64, |x, y| {
            if (16..48).contains(&x) && (16..48).contains(&y) {
                colour
            } else {
                Rgba([255, 255, 255, 255])
            }
        })
    }

    fn png_of(width: u32, height: u32, draw: impl Fn(u32, u32) -> Rgba<u8>) -> Vec<u8> {
        let mut image = RgbaImage::new(width, height);
        for (x, y, pixel) in image.enumerate_pixels_mut() {
            *pixel = draw(x, y);
        }
        let mut bytes = Vec::new();
        image
            .write_to(&mut std::io::Cursor::new(&mut bytes), ImageFormat::Png)
            .expect("encode test png");
        bytes
    }

    fn glyph(bytes: &[u8]) -> RgbaImage {
        let (png, _, _) = normalize_glyph_png(bytes).expect("normalize");
        image::load_from_memory_with_format(&png, ImageFormat::Png)
            .expect("decode glyph")
            .to_rgba8()
    }

    /// The shape every shipped design has, so an upload sits at the same size in
    /// a nametag as `dragon.png` does.
    #[test]
    fn matches_the_shipped_glyph_shape() {
        let opaque = png_of(400, 900, |_, _| Rgba([200, 30, 40, 255]));
        let (png, width, height) = normalize_glyph_png(&opaque).expect("normalize");
        assert_eq!(height, CANVAS_HEIGHT);
        // 400x900 fits by height: 62 rows tall, 28 columns wide, plus margins.
        assert_eq!(width, 28 + SIDE_MARGIN * 2);

        let image = image::load_from_memory_with_format(&png, ImageFormat::Png)
            .expect("decode")
            .to_rgba8();
        let (left, top, right, bottom) = visible_bounds(&image).expect("visible pixels");
        assert_eq!((left, right), (SIDE_MARGIN, width - SIDE_MARGIN - 1));
        assert_eq!(bottom - top + 1, CONTENT_HEIGHT);
        assert_eq!(top, 1, "artwork should be centred in the canvas");
    }

    /// A wide banner scaled purely by height would claim a comical advance, so
    /// width is the binding constraint there.
    #[test]
    fn bounds_the_width_of_a_wide_upload() {
        let banner = png_of(2000, 100, |_, _| Rgba([10, 200, 90, 255]));
        let (_, width, height) = normalize_glyph_png(&banner).expect("normalize");
        assert_eq!(width, CONTENT_MAX_WIDTH + SIDE_MARGIN * 2);
        assert_eq!(height, CANVAS_HEIGHT);

        let image = glyph(&banner);
        let (_, top, _, bottom) = visible_bounds(&image).expect("visible pixels");
        let content_height = bottom - top + 1;
        assert!(
            content_height < CONTENT_HEIGHT,
            "a 20:1 banner should end up shorter than the content box, got {content_height}"
        );
        // Centred vertically rather than pinned to the top.
        assert!(top > 1 && CANVAS_HEIGHT - bottom - 1 > 1, "top {top} bottom {bottom}");
    }

    /// Transparent padding is what makes a glyph float away from the name, and
    /// the advance comes from the opaque extent, so it has to go.
    #[test]
    fn crops_away_transparent_padding() {
        let padded = png_of(600, 600, |x, y| {
            if (250..350).contains(&x) && (200..400).contains(&y) {
                Rgba([255, 255, 255, 255])
            } else {
                Rgba([0, 0, 0, 0])
            }
        });
        // The 100x200 visible block keeps its aspect ratio: 31 columns for 62 rows.
        let (_, width, _) = normalize_glyph_png(&padded).expect("normalize");
        assert_eq!(width, 31 + SIDE_MARGIN * 2);
    }

    /// Straight resampling of unassociated alpha bleeds the colour of the fully
    /// transparent surround into the edge; premultiplying is what prevents it.
    #[test]
    fn does_not_darken_edges_of_a_soft_shape() {
        let disc = png_of(300, 300, |x, y| {
            let dx = f64::from(x) - 149.5;
            let dy = f64::from(y) - 149.5;
            if dx * dx + dy * dy <= 140.0 * 140.0 {
                Rgba([255, 255, 255, 255])
            } else {
                Rgba([0, 0, 0, 0])
            }
        });
        let image = glyph(&disc);
        for pixel in image.pixels() {
            if pixel[3] == 0 {
                continue;
            }
            let darkest = pixel[0].min(pixel[1]).min(pixel[2]);
            assert!(
                darkest >= 232,
                "white disc edge darkened to {:?} — alpha was not premultiplied",
                pixel
            );
        }
    }

    /// A glyph already the right size must survive untouched rather than be
    /// resampled into mush by a no-op scale.
    #[test]
    fn leaves_an_already_sized_glyph_crisp() {
        let checker = png_of(20, CONTENT_HEIGHT, |x, y| {
            if (x + y) % 2 == 0 {
                Rgba([255, 255, 255, 255])
            } else {
                Rgba([0, 0, 0, 255])
            }
        });
        let image = glyph(&checker);
        assert_eq!(image.dimensions(), (20 + SIDE_MARGIN * 2, CANVAS_HEIGHT));
        for pixel in image.pixels() {
            if pixel[3] == 0 {
                continue;
            }
            assert!(
                pixel[0] == 0 || pixel[0] == 255,
                "expected untouched pixels, got {:?}",
                pixel
            );
        }
    }

    /// The alpha floor is not a theoretical nicety: normalizing the real
    /// `nametag/carrot.png` has to land on the same glyph the shipped asset was
    /// built as, and with an `alpha != 0` crop it does not — that source has a
    /// halo of alpha-1 pixels over the whole 1126x1397 frame.
    #[test]
    fn reproduces_a_shipped_glyph_from_its_source_art() {
        let root = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .parent()
            .expect("repository root");
        let source = match std::fs::read(root.join("nametag/carrot.png")) {
            Ok(bytes) => bytes,
            // The source art is not needed to build the launcher, so a checkout
            // without it should not fail the suite.
            Err(_) => return,
        };
        let shipped = match std::fs::read(root.join("agent_build/nametag_assets/carrot.png")) {
            Ok(bytes) => bytes,
            Err(_) => return,
        };

        let (png, width, height) = normalize_glyph_png(&source).expect("normalize");
        let shipped_image = image::load_from_memory_with_format(&shipped, ImageFormat::Png)
            .expect("decode shipped glyph")
            .to_rgba8();
        assert_eq!(
            (width, height),
            shipped_image.dimensions(),
            "normalized glyph should be the size the shipped asset is"
        );

        let ours = image::load_from_memory_with_format(&png, ImageFormat::Png)
            .expect("decode our glyph")
            .to_rgba8();
        assert_eq!(
            visible_bounds(&ours),
            visible_bounds(&shipped_image),
            "artwork should sit exactly where the shipped asset puts it"
        );
    }

    /// The synthetic "leave transparent art alone" case uses a clean alpha of 0,
    /// but the real design art carries an alpha-1 haze across its whole frame.
    /// If that haze read as opaque the cut-out would treat the art as a photo on
    /// a backdrop and start eating into the drawing.
    #[test]
    fn leaves_the_shipped_design_art_alone() {
        let root = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .parent()
            .expect("repository root");
        let source = match std::fs::read(root.join("nametag/carrot.png")) {
            Ok(bytes) => bytes,
            Err(_) => return,
        };

        let prepared = prepare_upload_png(&source).expect("prepare shipped art");
        assert!(
            !prepared.removed_background,
            "art that is already cut out should be passed through untouched"
        );
    }

    /// The agent gates the uploaded file on these same eight bytes and refuses
    /// anything over 2 MB, so the encoder has to keep clearing both bars or the
    /// glyph is silently dropped at launch.
    #[test]
    fn writes_a_file_the_agent_will_accept() {
        let art = png_of(900, 900, |x, y| {
            Rgba([(x % 256) as u8, (y % 256) as u8, 200, 255])
        });
        let (png, _, _) = normalize_glyph_png(&art).expect("normalize");
        assert_eq!(&png[..PNG_MAGIC.len()], PNG_MAGIC);
        assert!(
            png.len() < 2 * 1024 * 1024,
            "glyph must stay under the agent's ceiling, got {} bytes",
            png.len()
        );
    }

    /// The case the feature exists for: a drawing sitting on a white sheet.
    #[test]
    fn cuts_a_flat_sheet_out_from_behind_the_artwork() {
        let logo = png_of(200, 200, |x, y| {
            if (60..140).contains(&x) && (60..140).contains(&y) {
                Rgba([20, 90, 200, 255])
            } else {
                Rgba([255, 255, 255, 255])
            }
        });
        let prepared = prepare_upload_png(&logo).expect("prepare");
        assert!(prepared.removed_background, "the white sheet should be gone");

        let image = image::load_from_memory_with_format(&prepared.png, ImageFormat::Png)
            .expect("decode")
            .to_rgba8();
        assert_eq!(*image.get_pixel(0, 0), Rgba([0, 0, 0, 0]), "corner should be clear");
        assert_eq!(
            visible_bounds(&image),
            Some((60, 60, 139, 139)),
            "only the drawing should be left visible"
        );
    }

    /// Removing the sheet is what lets the glyph be the drawing rather than the
    /// page it was drawn on, so the two steps have to compose.
    #[test]
    fn a_stripped_upload_normalizes_to_the_artwork_alone() {
        let logo = png_of(400, 400, |x, y| {
            if (100..300).contains(&x) && (150..250).contains(&y) {
                Rgba([240, 60, 60, 255])
            } else {
                Rgba([250, 250, 250, 255])
            }
        });
        let prepared = prepare_upload_png(&logo).expect("prepare");
        let (_, width, height) = normalize_glyph_png(&prepared.png).expect("normalize");
        assert_eq!(height, CANVAS_HEIGHT);
        // The 200x100 drawing keeps its 2:1 shape: 124 columns for 62 rows. Left
        // on its sheet it would have been a square, so this is the difference the
        // backdrop removal makes to what the nametag reserves.
        assert_eq!(width, 124 + SIDE_MARGIN * 2);
    }

    /// A hole the artwork encloses is the backdrop colour but is not backdrop;
    /// only a fill that spreads from the border can tell the difference.
    #[test]
    fn keeps_backdrop_coloured_pixels_the_artwork_encloses() {
        let ring = png_of(200, 200, |x, y| {
            let inside_outer = (40..160).contains(&x) && (40..160).contains(&y);
            let inside_hole = (90..110).contains(&x) && (90..110).contains(&y);
            if inside_outer && !inside_hole {
                Rgba([10, 10, 10, 255])
            } else {
                Rgba([255, 255, 255, 255])
            }
        });
        let prepared = prepare_upload_png(&ring).expect("prepare");
        assert!(prepared.removed_background);

        let image = image::load_from_memory_with_format(&prepared.png, ImageFormat::Png)
            .expect("decode")
            .to_rgba8();
        assert_eq!(
            *image.get_pixel(100, 100),
            Rgba([255, 255, 255, 255]),
            "the enclosed white square is part of the design"
        );
        assert_eq!(*image.get_pixel(5, 5), Rgba([0, 0, 0, 0]));
    }

    /// Art that already has an alpha channel has been cut out by whoever drew
    /// it; running a second pass over it can only eat into the drawing.
    #[test]
    fn leaves_already_transparent_art_alone() {
        let cut_out = png_of(200, 200, |x, y| {
            if (80..120).contains(&x) && (80..120).contains(&y) {
                Rgba([255, 255, 255, 255])
            } else {
                Rgba([0, 0, 0, 0])
            }
        });
        let prepared = prepare_upload_png(&cut_out).expect("prepare");
        assert!(!prepared.removed_background);
    }

    /// The point of the numbered layout: a second upload is a second nametag, not
    /// a replacement for the first.
    #[test]
    fn stores_more_than_one_upload() {
        let temp = temp_launcher("many");
        let launcher = &temp.launcher;

        let first = launcher
            .save_custom_nametag(None, "", Some(&upload_of(Rgba([200, 40, 40, 255]))))
            .expect("first");
        let second = launcher
            .save_custom_nametag(None, "Crown", Some(&upload_of(Rgba([40, 80, 220, 255]))))
            .expect("second");

        assert_eq!(first.id, "custom-1");
        assert_eq!(second.id, "custom-2");
        assert_ne!(first.icon_path, second.icon_path);
        // An unnamed upload still needs something on its card.
        assert_eq!(first.name, "Custom 1");
        assert_eq!(second.name, "Crown");

        let stored = launcher.list_custom_nametags().expect("list");
        assert_eq!(stored.len(), 2, "both uploads should be kept");

        assert_eq!(
            launcher.custom_nametag_icon_path("custom-2"),
            Some(PathBuf::from(&second.icon_path))
        );
        // A selection saved when there was only ever one upload still resolves.
        assert_eq!(
            launcher.custom_nametag_icon_path(CUSTOM_NAMETAG_ID),
            Some(PathBuf::from(&first.icon_path))
        );
        assert_eq!(launcher.custom_nametag_icon_path("custom-9"), None);
    }

    /// Renaming needs no file, and must not disturb the entry beside it.
    #[test]
    fn edits_one_upload_without_touching_the_others() {
        let temp = temp_launcher("edit");
        let launcher = &temp.launcher;

        let first = launcher
            .save_custom_nametag(None, "First", Some(&upload_of(Rgba([200, 40, 40, 255]))))
            .expect("first");
        let second = launcher
            .save_custom_nametag(None, "Second", Some(&upload_of(Rgba([40, 80, 220, 255]))))
            .expect("second");

        let renamed = launcher
            .save_custom_nametag(Some(&first.id), "Renamed", None)
            .expect("rename");
        assert_eq!(renamed.id, first.id);
        assert_eq!(renamed.name, "Renamed");
        assert_eq!(
            renamed.icon_path, first.icon_path,
            "a rename must not move the glyph"
        );

        // Replacing the image keeps the entry's identity, so the selection and the
        // card the user is looking at stay put.
        let replaced = launcher
            .save_custom_nametag(
                Some(&first.id),
                "Renamed",
                Some(&upload_of(Rgba([10, 200, 90, 255]))),
            )
            .expect("replace");
        assert_eq!(replaced.id, first.id);
        assert_eq!(replaced.icon_path, first.icon_path);

        let stored = launcher.list_custom_nametags().expect("list");
        assert_eq!(stored.len(), 2);
        assert_eq!(stored[0].name, "Renamed");
        assert_eq!(stored[1].name, second.name, "the other entry is untouched");
        assert_eq!(stored[1].icon_path, second.icon_path);

        assert!(launcher
            .save_custom_nametag(Some("custom-7"), "Nowhere", None)
            .is_err());
    }

    /// Removing an entry takes its files with it and leaves the rest selectable.
    #[test]
    fn deleting_an_upload_removes_its_files() {
        let temp = temp_launcher("delete");
        let launcher = &temp.launcher;

        let first = launcher
            .save_custom_nametag(None, "First", Some(&upload_of(Rgba([200, 40, 40, 255]))))
            .expect("first");
        let second = launcher
            .save_custom_nametag(None, "Second", Some(&upload_of(Rgba([40, 80, 220, 255]))))
            .expect("second");

        launcher.delete_custom_nametag(&first.id).expect("delete");
        assert!(!PathBuf::from(&first.icon_path).exists());
        assert!(PathBuf::from(&second.icon_path).is_file());

        let stored = launcher.list_custom_nametags().expect("list");
        assert_eq!(stored.len(), 1);
        assert_eq!(stored[0].id, second.id);
        // The next upload takes a fresh number rather than reusing custom-1.
        let third = launcher
            .save_custom_nametag(None, "Third", Some(&upload_of(Rgba([90, 90, 90, 255]))))
            .expect("third");
        assert_eq!(third.id, "custom-3");

        // Deleting what is already gone is what a stale gallery will ask for.
        assert!(launcher.delete_custom_nametag(&first.id).is_ok());
    }

    /// Upgrading must not lose the glyph someone already uploaded, so the single
    /// record the previous layout kept is imported on first read.
    #[test]
    fn imports_the_upload_an_older_launcher_stored() {
        let temp = temp_launcher("legacy");
        let launcher = &temp.launcher;

        let dir = launcher.custom_nametag_dir();
        fs::create_dir_all(&dir).expect("legacy dir");
        let (glyph, icon_width, icon_height) =
            normalize_glyph_png(&upload_of(Rgba([200, 40, 40, 255]))).expect("glyph");
        fs::write(dir.join("icon.png"), &glyph).expect("icon");
        fs::write(dir.join("source.png"), upload_of(Rgba([200, 40, 40, 255]))).expect("source");
        fs::write(
            dir.join("custom.json"),
            serde_json::json!({
                "name": "Old Upload",
                "source_path": dir.join("source.png").to_string_lossy(),
                "icon_path": dir.join("icon.png").to_string_lossy(),
                "icon_width": icon_width,
                "icon_height": icon_height,
                "updated_at": 1_700_000_000u64,
            })
            .to_string(),
        )
        .expect("legacy config");

        let stored = launcher.list_custom_nametags().expect("list");
        assert_eq!(stored.len(), 1, "the old upload should have been imported");
        assert_eq!(stored[0].id, "custom-1");
        assert_eq!(stored[0].name, "Old Upload");
        assert_eq!(
            PathBuf::from(&stored[0].icon_path),
            dir.join("custom-1").join("icon.png"),
            "its files should have moved into the entry's own directory"
        );
        assert!(PathBuf::from(&stored[0].icon_path).is_file());
        assert!(!dir.join("custom.json").exists(), "the old config is consumed");

        // Reading again goes through the index, and finds the same entry.
        let reread = launcher.list_custom_nametags().expect("reread");
        assert_eq!(reread.len(), 1);
        assert_eq!(reread[0].icon_path, stored[0].icon_path);

        // And a new upload lands beside it rather than on top of it.
        let added = launcher
            .save_custom_nametag(None, "New", Some(&upload_of(Rgba([40, 80, 220, 255]))))
            .expect("add");
        assert_eq!(added.id, "custom-2");
        assert_eq!(launcher.list_custom_nametags().expect("list").len(), 2);
    }

    /// Two cards showing the same picture cannot be told apart — and neither can
    /// the glyph they launch — so the second copy is refused.
    #[test]
    fn refuses_the_same_image_twice() {
        let temp = temp_launcher("same-image");
        let launcher = &temp.launcher;
        // The same drawing, placed on sheets of different sizes.
        let drawing = |width: u32, height: u32, left: u32, top: u32| {
            png_of(width, height, |x, y| {
                if (left..left + 32).contains(&x) && (top..top + 32).contains(&y) {
                    Rgba([200, 40, 40, 255])
                } else {
                    Rgba([0, 0, 0, 0])
                }
            })
        };

        let first = launcher
            .save_custom_nametag(None, "Crown", Some(&drawing(64, 64, 16, 16)))
            .expect("first");

        let error = launcher
            .save_custom_nametag(None, "Crown II", Some(&drawing(64, 64, 16, 16)))
            .expect_err("the same picture should not be stored twice");
        assert!(
            error.contains("Crown"),
            "the message should name the entry that already has it, got {error}"
        );

        // What is compared is the normalized glyph rather than the bytes that
        // arrived, so the same drawing on a bigger sheet is caught as well.
        assert!(launcher
            .save_custom_nametag(None, "Padded", Some(&drawing(120, 96, 40, 30)))
            .is_err());

        let stored = launcher.list_custom_nametags().expect("list");
        assert_eq!(stored.len(), 1, "only the first copy should be kept");
        assert_eq!(stored[0].id, first.id);

        // A different picture is still welcome.
        launcher
            .save_custom_nametag(None, "Other", Some(&upload_of(Rgba([40, 80, 220, 255]))))
            .expect("a different image");
        assert_eq!(launcher.list_custom_nametags().expect("list").len(), 2);
    }

    /// Replacing an entry's image with the one it already has is a re-save, not a
    /// duplicate: the editor sends the picture back whenever its card is open.
    #[test]
    fn allows_re_saving_an_entry_with_its_own_image() {
        let temp = temp_launcher("re-save");
        let launcher = &temp.launcher;
        let own = upload_of(Rgba([200, 40, 40, 255]));
        let neighbours = upload_of(Rgba([40, 80, 220, 255]));

        let first = launcher
            .save_custom_nametag(None, "Crown", Some(&own))
            .expect("first");
        launcher
            .save_custom_nametag(None, "Other", Some(&neighbours))
            .expect("second");

        let resaved = launcher
            .save_custom_nametag(Some(&first.id), "Crown Deluxe", Some(&own))
            .expect("its own image is not a duplicate");
        assert_eq!(resaved.id, first.id);
        assert_eq!(resaved.name, "Crown Deluxe");
        assert_eq!(resaved.icon_path, first.icon_path);

        // It cannot take the image the entry beside it is showing, though.
        assert!(launcher
            .save_custom_nametag(Some(&first.id), "Crown Deluxe", Some(&neighbours))
            .is_err());
        // Nor the name.
        assert!(launcher
            .save_custom_nametag(Some(&first.id), "Other", None)
            .is_err());

        let stored = launcher.list_custom_nametags().expect("list");
        assert_eq!(stored.len(), 2);
        assert_eq!(stored[0].name, "Crown Deluxe");
        assert_eq!(stored[1].name, "Other");
    }

    /// A record with no name — all the single-upload layout ever wrote — falls
    /// back to a number, and that number can be the very name the card beside it
    /// carries. The nameless one moves, so what someone typed stays put.
    #[test]
    fn repairs_names_an_older_index_left_alike() {
        let temp = temp_launcher("names");
        let launcher = &temp.launcher;

        let nameless = launcher
            .save_custom_nametag(None, "First", Some(&upload_of(Rgba([200, 40, 40, 255]))))
            .expect("first");
        let typed = launcher
            .save_custom_nametag(None, "Custom 1", Some(&upload_of(Rgba([40, 80, 220, 255]))))
            .expect("second");

        let index_path = launcher.custom_nametag_index_path();
        let mut index: Vec<serde_json::Value> =
            serde_json::from_str(&fs::read_to_string(&index_path).expect("index"))
                .expect("parse index");
        index[0]["name"] = serde_json::Value::String(String::new());
        fs::write(&index_path, serde_json::to_string(&index).expect("encode"))
            .expect("rewrite index");

        let stored = launcher.list_custom_nametags().expect("list");
        assert_eq!(stored.len(), 2);
        assert_eq!(stored[0].id, nameless.id);
        assert_eq!(stored[1].name, typed.name, "a typed name is left alone");
        assert_eq!(
            stored[0].name, "Custom 2",
            "the nameless card is numbered around the one that has a name"
        );

        // Written back, so the repair is not redone on every read.
        assert!(fs::read_to_string(&index_path)
            .expect("index")
            .contains("Custom 2"));
        let reread = launcher.list_custom_nametags().expect("reread");
        assert_eq!(reread[0].name, "Custom 2");
    }

    /// Whatever the launcher calls an upload, the agent only knows one custom id.
    #[test]
    fn every_upload_launches_under_the_reserved_id() {
        assert_eq!(agent_nametag_id("custom-4"), CUSTOM_NAMETAG_ID);
        assert_eq!(agent_nametag_id(CUSTOM_NAMETAG_ID), CUSTOM_NAMETAG_ID);
        assert_eq!(agent_nametag_id("dragon"), "dragon");
        assert_eq!(agent_nametag_id(""), "");
        assert!(is_custom_selection("custom-12"));
        assert!(!is_custom_selection("carrot"));
    }

    /// A photograph has no flat sheet behind it, and guessing at one would carve
    /// a bite out of the picture.
    #[test]
    fn leaves_a_busy_image_alone() {
        let noisy = png_of(120, 120, |x, y| {
            Rgba([
                ((x * 7 + y * 3) % 256) as u8,
                ((x * 3 + y * 11) % 256) as u8,
                ((x * 13 + y * 5) % 256) as u8,
                255,
            ])
        });
        let prepared = prepare_upload_png(&noisy).expect("prepare");
        assert!(!prepared.removed_background);
    }

    /// A solid rectangle is all backdrop by this measure; erasing it would hand
    /// the user an empty glyph, so it stays as uploaded.
    #[test]
    fn leaves_an_image_that_is_nothing_but_backdrop_alone() {
        let flat = png_of(120, 120, |_, _| Rgba([30, 160, 90, 255]));
        let prepared = prepare_upload_png(&flat).expect("prepare");
        assert!(!prepared.removed_background);
        assert!(normalize_glyph_png(&prepared.png).is_ok());
    }

    /// The antialiased ring around a shape is a blend of drawing and sheet. Hard
    /// thresholding it leaves a staircase, so those pixels fade instead.
    #[test]
    fn fades_the_antialiased_rim_rather_than_stepping_it() {
        let soft = png_of(160, 160, |x, y| {
            let dx = f64::from(x) - 79.5;
            let dy = f64::from(y) - 79.5;
            let radius = (dx * dx + dy * dy).sqrt();
            // A black disc blurring into white over four pixels.
            let mix = ((radius - 40.0) / 4.0).clamp(0.0, 1.0);
            let value = (mix * 255.0).round() as u8;
            Rgba([value, value, value, 255])
        });
        let prepared = prepare_upload_png(&soft).expect("prepare");
        assert!(prepared.removed_background);

        let image = image::load_from_memory_with_format(&prepared.png, ImageFormat::Png)
            .expect("decode")
            .to_rgba8();
        let partial = image
            .pixels()
            .filter(|pixel| pixel[3] > 0 && pixel[3] < 255)
            .count();
        assert!(partial > 0, "the blurred rim should keep intermediate alpha");
    }

    /// Whatever the editor previews is what gets saved, so the prepared bytes
    /// have to stay inside the limit the save path enforces.
    #[test]
    fn keeps_a_prepared_upload_within_the_save_limit() {
        let big = png_of(2400, 1800, |x, y| {
            if (300..2100).contains(&x) && (250..1550).contains(&y) {
                Rgba([((x + y) % 256) as u8, 40, 90, 255])
            } else {
                Rgba([255, 255, 255, 255])
            }
        });
        let prepared = prepare_upload_png(&big).expect("prepare");
        assert!(prepared.width.max(prepared.height) <= PREVIEW_MAX_EDGE);
        assert!(
            prepared.png.len() <= MAX_UPLOAD_BYTES,
            "prepared PNG was {} bytes",
            prepared.png.len()
        );
        assert!(normalize_glyph_png(&prepared.png).is_ok());
    }

    /// A sheet with a shadow or a second surface down one side is two tones, and
    /// erasing only the more common of them leaves the other as an opaque slab
    /// beside the drawing — which the glyph would then crop to.
    #[test]
    fn cuts_a_two_tone_backdrop_out() {
        let logo = png_of(200, 200, |x, y| {
            if (60..140).contains(&x) && (60..140).contains(&y) {
                Rgba([20, 90, 200, 255])
            } else if x < 120 {
                Rgba([255, 255, 255, 255])
            } else {
                // Far enough from white that a single-tone guess cannot reach it.
                Rgba([196, 196, 196, 255])
            }
        });
        let prepared = prepare_upload_png(&logo).expect("prepare");
        assert!(prepared.removed_background);

        let image = image::load_from_memory_with_format(&prepared.png, ImageFormat::Png)
            .expect("decode")
            .to_rgba8();
        assert_eq!(*image.get_pixel(5, 5), Rgba([0, 0, 0, 0]), "white side");
        assert_eq!(*image.get_pixel(195, 5), Rgba([0, 0, 0, 0]), "grey side");
        assert_eq!(
            visible_bounds(&image),
            Some((60, 60, 139, 139)),
            "only the drawing should be left visible"
        );
    }

    /// A photographed sheet is never one flat colour: it shades off towards the
    /// corners. Matching a fixed tolerance stops partway and leaves a band, so
    /// the fill follows the shading as long as it changes gently per pixel.
    #[test]
    fn follows_a_shaded_backdrop() {
        let shaded = png_of(400, 400, |x, y| {
            if (150..250).contains(&x) && (150..250).contains(&y) {
                Rgba([220, 40, 40, 255])
            } else {
                // 255 at the top down to 55 at the bottom. No handful of tones
                // covers that range, so most of it is erased for shading gently
                // rather than for matching anything the border settled on.
                let value = 255 - (y * 200 / 399) as u8;
                Rgba([value, value, value, 255])
            }
        });
        let prepared = prepare_upload_png(&shaded).expect("prepare");
        assert!(prepared.removed_background);

        let image = image::load_from_memory_with_format(&prepared.png, ImageFormat::Png)
            .expect("decode")
            .to_rgba8();
        assert_eq!(
            visible_bounds(&image),
            Some((150, 150, 249, 249)),
            "the whole shaded sheet should go, not just the end that matched"
        );
    }

    /// Following shading has to stop somewhere, and the stop is the frame's own
    /// palette rather than a fixed radius. An airbrushed subject fading into the
    /// sheet is gentle enough per pixel to be walked all the way to its core, so
    /// what saves it is that its core is a colour the frame never shows.
    #[test]
    fn stops_at_a_colour_the_border_never_shows() {
        let airbrushed = png_of(200, 200, |x, y| {
            let dx = f64::from(x) - 99.5;
            let dy = f64::from(y) - 99.5;
            let radius = (dx * dx + dy * dy).sqrt();
            if radius >= 60.0 {
                return Rgba([250, 250, 250, 255]);
            }
            // Fades from the sheet at its rim to deep blue at the middle, never
            // moving more than a few levels per pixel in any direction.
            let mix = 1.0 - radius / 60.0;
            let blend = |from: f64, to: f64| (from + (to - from) * mix).round() as u8;
            Rgba([
                blend(250.0, 20.0),
                blend(250.0, 40.0),
                blend(250.0, 180.0),
                255,
            ])
        });
        let image = image::load_from_memory_with_format(&airbrushed, ImageFormat::Png)
            .expect("decode")
            .to_rgba8();
        let stripped = strip_backdrop(&image).expect("the flat sheet should still go");

        assert_eq!(
            stripped.get_pixel(100, 100)[3],
            255,
            "the subject's core was walked into and erased"
        );
        let (left, top, right, bottom) = visible_bounds(&stripped).expect("subject");
        assert!(
            left > 20 && top > 20 && right < 179 && bottom < 179,
            "the sheet around the subject should be gone, kept {:?}",
            (left, top, right, bottom)
        );
    }

    /// The outline of a drawing on a sheet is a blend of the two. Leaving that
    /// blend opaque traces a pale line around the glyph in game, so the sheet's
    /// share is divided back out and becomes the pixel's transparency instead.
    #[test]
    fn unmixes_the_sheet_out_of_an_antialiased_edge() {
        let antialiased = png_of(200, 200, |x, y| {
            if (60..140).contains(&x) && (60..140).contains(&y) {
                Rgba([0, 0, 0, 255])
            } else if (59..141).contains(&x) && (59..141).contains(&y) {
                // One ring of half sheet, half drawing, as any resampled or
                // photographed outline is.
                Rgba([128, 128, 128, 255])
            } else {
                Rgba([255, 255, 255, 255])
            }
        });
        let prepared = prepare_upload_png(&antialiased).expect("prepare");
        assert!(prepared.removed_background);

        let image = image::load_from_memory_with_format(&prepared.png, ImageFormat::Png)
            .expect("decode")
            .to_rgba8();
        let rim = *image.get_pixel(59, 100);
        assert!(
            (110..=145).contains(&rim[3]),
            "a half-and-half edge should end up about half transparent, got {rim:?}"
        );
        assert!(
            rim[0].max(rim[1]).max(rim[2]) <= 24,
            "the sheet should be divided out, leaving the drawing's own colour, got {rim:?}"
        );
        assert_eq!(*image.get_pixel(100, 100), Rgba([0, 0, 0, 255]), "art kept");
    }

    /// A speck of dirt costs far more than its size: the glyph is cropped to
    /// whatever is still visible, so one mark in a corner shrinks the drawing to
    /// make room for it.
    #[test]
    fn drops_a_speck_of_dirt_from_the_sheet() {
        let dirty = png_of(200, 200, |x, y| {
            if (60..140).contains(&x) && (60..140).contains(&y) {
                Rgba([20, 90, 200, 255])
            } else if (5..8).contains(&x) && (5..8).contains(&y) {
                Rgba([40, 40, 40, 255])
            } else {
                Rgba([255, 255, 255, 255])
            }
        });
        let prepared = prepare_upload_png(&dirty).expect("prepare");
        let image = image::load_from_memory_with_format(&prepared.png, ImageFormat::Png)
            .expect("decode")
            .to_rgba8();
        assert_eq!(
            visible_bounds(&image),
            Some((60, 60, 139, 139)),
            "the crop should follow the drawing, not a fleck of dirt"
        );
    }

    /// The other side of that: a small piece of the design is not dirt, and the
    /// margin between the two has to be wide enough to tell them apart.
    #[test]
    fn keeps_a_small_second_element_of_the_design() {
        let two_part = png_of(200, 200, |x, y| {
            let main = (60..140).contains(&x) && (60..140).contains(&y);
            let mark = (150..175).contains(&x) && (95..105).contains(&y);
            if main || mark {
                Rgba([20, 90, 200, 255])
            } else {
                Rgba([255, 255, 255, 255])
            }
        });
        let prepared = prepare_upload_png(&two_part).expect("prepare");
        let image = image::load_from_memory_with_format(&prepared.png, ImageFormat::Png)
            .expect("decode")
            .to_rgba8();
        assert_eq!(
            visible_bounds(&image),
            Some((60, 60, 174, 139)),
            "both parts of the design should survive"
        );
    }

    #[test]
    fn rejects_input_the_game_could_not_render() {
        let jpeg_ish = b"\xff\xd8\xff\xe0nonsense".to_vec();
        assert!(normalize_glyph_png(&jpeg_ish)
            .unwrap_err()
            .contains("not a PNG"));

        let truncated = {
            let mut bytes = png_of(4, 4, |_, _| Rgba([1, 2, 3, 255]));
            bytes.truncate(bytes.len() / 2);
            bytes
        };
        assert!(normalize_glyph_png(&truncated).is_err());

        let blank = png_of(64, 64, |_, _| Rgba([0, 0, 0, 0]));
        assert!(normalize_glyph_png(&blank)
            .unwrap_err()
            .contains("nothing visible"));
    }
}
