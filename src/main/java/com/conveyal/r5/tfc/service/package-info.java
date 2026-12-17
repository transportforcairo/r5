/**
 * Transport for Cairo's engine service: a small HTTP server that loads R5 networks for configured cities and answers
 * single-origin travel time requests, optionally limited by fares. It is TfC's own code, kept in this package so it
 * can move to a separate repository later; it is not meant for upstream R5.
 *
 * Start it with {@link com.conveyal.r5.tfc.service.EngineService#main} and a JSON configuration file (see
 * {@link com.conveyal.r5.tfc.service.ServiceConfig}).
 */
package com.conveyal.r5.tfc.service;
