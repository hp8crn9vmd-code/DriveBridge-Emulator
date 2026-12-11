package com.drivebridge.emulator;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class ScreenProfileTest {
    @Test public void autoMeasuresTheViewportIncludingRotation() {
        assertEquals(new ScreenProfile.Size(1920, 720), ScreenProfile.select(0, 0, 0, 1920, 720, 0));
        assertEquals(new ScreenProfile.Size(720, 1920), ScreenProfile.select(0, 0, 0, 1920, 720, 90));
    }

    @Test public void customProfilesAcceptSquareAndVerticalWithoutStretching() {
        int custom = ScreenProfile.CUSTOM;
        assertEquals(new ScreenProfile.Size(1080, 1080), ScreenProfile.select(custom, 1080, 1080, 0, 0, 0));
        assertEquals(new ScreenProfile.Size(1080, 1920), ScreenProfile.select(custom, 1080, 1920, 0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> ScreenProfile.validate(4096, 4096));
        assertThrows(IllegalArgumentException.class, () -> ScreenProfile.validate(721, 1280));
    }

    @Test public void viewportFitsOrCropsAndKeepsTheSameTouchBasis() {
        assertEquals(new ScreenProfile.Size(800, 450), ScreenProfile.layout(1920, 1080, 800, 480, 0, false));
        assertEquals(new ScreenProfile.Size(853, 480), ScreenProfile.layout(1920, 1080, 800, 480, 0, true));
        assertEquals(new ScreenProfile.Size(480, 270), ScreenProfile.layout(1920, 1080, 800, 480, 90, false));
        assertEquals(0, ScreenProfile.coordinate(-10, 800, 1920));
        assertEquals(960, ScreenProfile.coordinate(400, 800, 1920));
        assertEquals(1919, ScreenProfile.coordinate(900, 800, 1920));
    }
}
