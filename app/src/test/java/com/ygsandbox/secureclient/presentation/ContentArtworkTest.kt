package com.ygsandbox.secureclient.presentation

import org.junit.Assert.assertEquals
import org.junit.Test

class ContentArtworkTest {
    @Test fun absentOrUndecodableImageHasNoImageSlot() {
        assertEquals(ArtworkTreatment.Text, artworkTreatment(-1, -1))
        assertEquals(ArtworkTreatment.Text, artworkTreatment(120, 0))
    }

    @Test fun smallAndExtremeImagesAreOnlyUsedForAtmosphere() {
        assertEquals(ArtworkTreatment.Atmosphere, artworkTreatment(72, 50))
        assertEquals(ArtworkTreatment.Atmosphere, artworkTreatment(750, 125))
        assertEquals(ArtworkTreatment.Atmosphere, artworkTreatment(150, 420))
    }

    @Test fun usablePortraitLandscapeAndSquareArtworkKeepsTheCover() {
        assertEquals(ArtworkTreatment.Cover, artworkTreatment(400, 600))
        assertEquals(ArtworkTreatment.Cover, artworkTreatment(1920, 1080))
        assertEquals(ArtworkTreatment.Cover, artworkTreatment(100, 100))
    }
}
