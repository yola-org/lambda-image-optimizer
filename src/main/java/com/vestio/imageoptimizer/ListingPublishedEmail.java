package com.vestio.imageoptimizer;

import java.util.UUID;

record ListingPublishedEmail(UUID deliveryId, String recipient, UUID listingId, String title) { }
