package com.conveyal.gtfs;

import com.conveyal.gtfs.model.Entity;
import com.conveyal.gtfs.model.Route;
import com.conveyal.gtfs.model.StopTime;
import gnu.trove.list.TIntList;
import gnu.trove.list.array.TIntArrayList;

import java.util.ArrayList;
import java.util.List;

/**
 * Used as a map key when grouping trips by stop pattern and pick/drop sequences. Note that this includes the routeId,
 * so the same sequence of stops on two different routes makes two different patterns.
 * The continuous pick-up and drop-off codes are also part of the key, after applying the route's defaults, so trips
 * that allow continuous stopping on different hops are not grouped together.
 * These objects are not intended for use outside the grouping process.
 */
public class TripPatternKey {

    public String routeId;
    public List<String> stops = new ArrayList<>();
    public TIntList pickupTypes = new TIntArrayList();
    public TIntList dropoffTypes = new TIntArrayList();
    public TIntList continuousPickups = new TIntArrayList();
    public TIntList continuousDropOffs = new TIntArrayList();

    /** The route-level defaults for continuous pick-up and drop-off, possibly INT_MISSING. */
    private final int routeContinuousPickup;
    private final int routeContinuousDropOff;

    public TripPatternKey (String routeId) {
        this.routeId = routeId;
        this.routeContinuousPickup = Entity.INT_MISSING;
        this.routeContinuousDropOff = Entity.INT_MISSING;
    }

    /** @param route the trip's route, whose continuous pick-up and drop-off values are the defaults for its hops */
    public TripPatternKey (Route route) {
        this.routeId = route.route_id;
        this.routeContinuousPickup = route.continuousPickup();
        this.routeContinuousDropOff = route.continuousDropOff();
    }

    public void addStopTime (StopTime st) {
        stops.add(st.stop_id);
        pickupTypes.add(st.pickup_type);
        dropoffTypes.add(st.drop_off_type);
        continuousPickups.add(StopTime.continuousStopping(st.continuousPickup(), routeContinuousPickup));
        continuousDropOffs.add(StopTime.continuousStopping(st.continuousDropOff(), routeContinuousDropOff));
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;

        TripPatternKey that = (TripPatternKey) o;

        if (dropoffTypes != null ? !dropoffTypes.equals(that.dropoffTypes) : that.dropoffTypes != null) return false;
        if (pickupTypes != null ? !pickupTypes.equals(that.pickupTypes) : that.pickupTypes != null) return false;
        if (!continuousPickups.equals(that.continuousPickups)) return false;
        if (!continuousDropOffs.equals(that.continuousDropOffs)) return false;
        if (routeId != null ? !routeId.equals(that.routeId) : that.routeId != null) return false;
        if (stops != null ? !stops.equals(that.stops) : that.stops != null) return false;

        return true;
    }

    @Override
    public int hashCode() {
        int result = routeId != null ? routeId.hashCode() : 0;
        result = 31 * result + (stops != null ? stops.hashCode() : 0);
        result = 31 * result + (pickupTypes != null ? pickupTypes.hashCode() : 0);
        result = 31 * result + (dropoffTypes != null ? dropoffTypes.hashCode() : 0);
        result = 31 * result + continuousPickups.hashCode();
        result = 31 * result + continuousDropOffs.hashCode();
        return result;
    }

}
