package com.pulseguard.backend.delivery;

/** Where a delivery stands. The names match the values allowed by {@code ck_delivery_status} in the database. */
public enum DeliveryStatus {
    PENDING,
    DELIVERED,
    RETRYING,
    DLQ
}
