package com.aptos.inventory.allocation;

/** A location on a flat km grid. Distance is straight-line. */
public record Point(double x, double y) {

    public double distanceTo(double otherX, double otherY) {
        return Math.hypot(x - otherX, y - otherY);
    }
}
