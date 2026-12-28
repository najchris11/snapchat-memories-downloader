package com.najdev.snapvault

// IosMediaProcessor writes embedded photo metadata with ImageIO. Videos receive only a
// filesystem modification date, not embedded date/location metadata. IosZipPipelineRunner
// composites photo overlays with CoreGraphics and video overlays with AVFoundation.
actual val platformMediaCapabilities = iosMediaCapabilities
