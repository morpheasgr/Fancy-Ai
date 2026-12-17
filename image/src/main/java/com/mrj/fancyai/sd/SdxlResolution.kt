package com.mrj.fancyai.sd

data class SdxlResolution(val width: Int, val height: Int) {
    companion object {
        /** Current QNN SDXL packages use the fixed 1024×1024 graph. */
        val FIXED = SdxlResolution(1024, 1024)
    }
}

/**
 * Aspect ratios for the fixed-canvas NPU SDXL packages. The image is made inside the
 * 1024×1024 canvas and cropped, so the long side stays 1024 and the short side is a
 * multiple of 16 (the crop then lands on whole latent pixels).
 */
enum class SdxlAspect(val label: String, val width: Int, val height: Int) {
    SQUARE("1:1", 1024, 1024),
    PORTRAIT_9_16("9:16", 576, 1024),
    LANDSCAPE_16_9("16:9", 1024, 576),
    PORTRAIT_3_4("3:4", 768, 1024),
    LANDSCAPE_4_3("4:3", 1024, 768),
    PORTRAIT_2_3("2:3", 688, 1024),
    LANDSCAPE_3_2("3:2", 1024, 688),
    ;

    companion object {
        fun fromName(name: String?): SdxlAspect = entries.firstOrNull { it.name == name } ?: SQUARE

        /** The aspect whose size is exactly [width]×[height], or square. */
        fun of(width: Int, height: Int): SdxlAspect =
            entries.firstOrNull { it.width == width && it.height == height } ?: SQUARE
    }
}
