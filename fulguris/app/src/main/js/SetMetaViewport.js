/*
 * The contents of this file are subject to the Common Public Attribution License Version 1.0.
 * (the "License"); you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at:
 * https://github.com/Slion/Fulguris/blob/main/LICENSE.CPAL-1.0.
 * The License is based on the Mozilla Public License Version 1.1, but Sections 14 and 15 have been
 * added to cover use of software over a computer network and provide for limited attribution for
 * the Original Developer. In addition, Exhibit A has been modified to be consistent with Exhibit B.
 *
 * Software distributed under the License is distributed on an "AS IS" basis, WITHOUT WARRANTY OF
 * ANY KIND, either express or implied. See the License for the specific language governing rights
 * and limitations under the License.
 *
 * The Original Code is Fulguris.
 *
 * The Original Developer is the Initial Developer.
 * The Initial Developer of the Original Code is Stéphane Lenclud.
 *
 * All portions of the code written by Stéphane Lenclud are Copyright © 2020 Stéphane Lenclud.
 * All Rights Reserved.
 */

{
    'use strict';
    // Always update desired desktop width percentage, then run once
    window.__fulgurisDesktopWidth = $width$;
    main();

    /**
     * This script entry point
     */
    function main() {
        var width = window.__fulgurisDesktopWidth || $width$;
        // We used this to check that our HTML page already available
        //log(document.documentElement.outerHTML);

        // Create our own meta viewport element
        var metaViewport = document.createElement("meta");
        metaViewport.setAttribute("name", "viewport");
        // Support dealing with multiple meta viewport elements, that's notably the case on vimeo.com
        var metaViewports = document.querySelectorAll('meta[name="viewport"]');
        // Remove all existing meta viewport elements
        metaViewports.forEach((aMetaViewport) => {
          //log("remove meta viewport: " + aMetaViewport.outerHTML);
          if (aMetaViewport.hasAttribute('data-fulguris')) {
            // We already injected our own meta viewport, don't remove it
            metaViewport = aMetaViewport
            log("found our meta viewport");
          } else {
            // That meta viewport is not ours, remove it
            log("remove page viewport");
            aMetaViewport.remove();
          }
        });

        // Fetch our HTML head element
        var head = document.getElementsByTagName('head')[0]
        if (head==null) {
            // No head element to inject our meta viewport, bail out then
            log("document has no head yet");
            return;
        }

        var widthOrg = (window.screen && window.screen.width > 0)
            ? Math.min(window.screen.width, window.innerWidth || window.screen.width)
            : window.innerWidth;

        // Check if that meta viewport is ours
        if (metaViewport.hasAttribute('data-fulguris')) {
            // We already did our thing, bail out then
            log("meta viewport already set");
            widthOrg = metaViewport.getAttribute('data-fulguris');
            log("set it again anyway");
            // We notably can't return here for walmart.com otherwise desktop mode ain't working for some reason
            //return;
        }

        var desiredContent = metaViewportContent(width, widthOrg);

        // If our meta viewport is already attached with the exact same content,
        // do NOT touch the DOM on toolbar show/hide resize events — mutating it
        // during scroll causes Chromium to zoom in and out jitterily.
        if (metaViewport.hasAttribute('data-fulguris') &&
            metaViewport.parentNode === head &&
            metaViewport.getAttribute('content') === desiredContent) {
            return;
        }

        metaViewport.setAttribute('content', desiredContent);
        // Mark this meta element as being from us and remember the original width
        // By saving the original width we avoid growing on every resize
        metaViewport.setAttribute('data-fulguris', widthOrg);
        if (metaViewport.parentNode !== head) {
            head.appendChild(metaViewport);
        }
    }

    /**
     * Construct meta viewport content from provided width percentage by computing width and scale.
     * @param aWidth The viewport width we should use in percentage of our actual width.
     */
    function metaViewportContent(aWidthPercent, aWidth) {
        // Compute our width in device independent pixels (DIP) from its percentage of our original width
        var computedWidth = (aWidth * aWidthPercent) / 100;
        // Compute our scale to fit our content to our page
        var scale = aWidth / computedWidth;
        // Some debug logs
        log("width percentage: " + aWidthPercent);
        log("window.innerWidth: " + window.innerWidth);
        log("width original: " + aWidth);
        log("computed width: " + computedWidth);
        log("scale: " + scale);
        // Construct meta viewport content attribute
        return 'width=' + computedWidth + ', user-scalable=1, initial-scale=' + scale;
    }

    /**
     * Allow us to easily disable our logs.
     * @param aString String to log
     */
    function log(aString) {
        console.log("Fulguris: " + aString);
    }

    // Register resize/load/fullscreen listeners only ONCE per document so repeated injections
    // never pile up listeners, and ignore height-only resizes (toolbar show/hide).
    if (!window.__fulgurisViewportHooked) {
        window.__fulgurisViewportHooked = true;
        var lastOrientationWidth = window.screen ? window.screen.width : window.innerWidth;
        window.addEventListener('resize', () => {
            if (document.fullscreenElement || document.webkitFullscreenElement) {
                return;
            }
            var curW = window.screen ? window.screen.width : window.innerWidth;
            if (curW === lastOrientationWidth) {
                return;
            }
            lastOrientationWidth = curW;
            log("orientation width changed: " + curW);
            main();
        });
        window.addEventListener('load', () => {
            if (!document.fullscreenElement && !document.webkitFullscreenElement) {
                main();
            }
        });
        var onFullscreenChange = () => {
            var mv = document.querySelector('meta[name="viewport"][data-fulguris]');
            if (document.fullscreenElement || document.webkitFullscreenElement) {
                // Reset to 1:1 device viewport while video is fullscreen so it fills 100% of screen
                if (mv) {
                    mv.setAttribute('content', 'width=device-width, initial-scale=1.0');
                }
            } else {
                // Restore Desktop Mode viewport when exiting fullscreen
                main();
            }
        };
        document.addEventListener('fullscreenchange', onFullscreenChange);
        document.addEventListener('webkitfullscreenchange', onFullscreenChange);
    }

}