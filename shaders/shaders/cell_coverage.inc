// Recomp Boy LCD grid. Each screen sample covers a rectangle in source texels.
// Above 1.5x zoom each axis can touch at most one gutter. Subtract its overlap
// from the sample width. At smaller scales grid strength is zero.
float lcd_coverage(float center, float width, float gutter) {
    float distance_to_edge = abs(fract(center + 0.5) - 0.5);
    float intersection = 0.5 * (width + gutter) - distance_to_edge;
    return 1.0 - clamp(intersection, 0.0, min(width, gutter)) / width;
}
