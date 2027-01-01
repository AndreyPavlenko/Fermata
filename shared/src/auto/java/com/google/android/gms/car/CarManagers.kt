// Fermata uses none of these, but the host loads its implementations to clear their caches when an activity stops.
// A missing type crashes the app at that moment, so all are declared. The host calls only its own implementations.
package com.google.android.gms.car

interface CarFirstPartyManager

interface CarInfoManager

interface CarMessageManager

interface CarNavigationStatusManager

interface CarSensorManager

interface CarVendorExtensionManager
