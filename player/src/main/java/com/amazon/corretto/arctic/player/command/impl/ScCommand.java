/*
 *   Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 *
 *   Licensed under the Apache License, Version 2.0 (the "License").
 *   You may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package com.amazon.corretto.arctic.player.command.impl;

import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ForkJoinPool;
import java.util.stream.Collectors;

import com.amazon.corretto.arctic.common.command.ArcticCommand;
import com.amazon.corretto.arctic.common.model.ArcticResultTuple;
import com.amazon.corretto.arctic.common.model.TestId;
import com.amazon.corretto.arctic.player.backend.pixel.PixelImageComparator;
import com.amazon.corretto.arctic.player.gui.ScreenCheckReview;
import com.amazon.corretto.arctic.player.model.ArcticDiffImages;
import com.amazon.corretto.arctic.player.model.FailureId;
import com.amazon.corretto.arctic.player.model.PixelCheckFailure;
import com.amazon.corretto.arctic.player.results.ArcticScFailureKeeper;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * ArcticCommand used to review and manipulate ScreenshotChecks. It contains four different modes:
 * - list: Prints all the recorded failures
 * - clear: Removes recorded failures (but not other test execution data.
 * - review: Review the next failure, or every failure matching a filter.
 * - all: Review all the failures.
 */
public final class ScCommand extends ArcticCommand {
    private static final Logger log = LoggerFactory.getLogger(ScCommand.class);
    public static final String[] COMMAND_LINE = new String[]{"sc"};

    /**
     * Maximum number of alternatives a failure can have for its diff images to be generated in the background while
     * the previous failure is still being reviewed. Beyond this, the background prefetch is skipped so that two large
     * sets of images are not held in memory at the same time, which can exhaust the heap.
     */
    private static final int ALTERNATIVE_PREFETCH_LIMIT = 8;

    private final ArcticScFailureKeeper failureManager;
    private final PixelImageComparator imgComparator;
    private final Provider<ScreenCheckReview> reelProvider;
    private ScreenCheckReview reel;

    /**
     * Creates a new instance of the command.
     *
     * @param failureManager To retrieve failures and send updates after reviewing
     * @param imgComparator  To calculate the differences between images
     * @param reelProvider   An injection provider to get the reel. This is a provider to avoid building the UI until
     *                       requested.
     */
    @Inject
    public ScCommand(final ArcticScFailureKeeper failureManager, final PixelImageComparator imgComparator,
                     final Provider<ScreenCheckReview> reelProvider) {
        this.failureManager = failureManager;
        this.imgComparator = imgComparator;
        this.reelProvider = reelProvider;
    }

    @Override
    public String run(final String... args) {
        if (args.length < 2) {
            return getHelp();
        }
        if (reel == null) {
            reel = reelProvider.get();
        }

        switch (args[1]) {
            case "list":
                return list();
            case "clear":
                return clear();
            case "review":
                return args.length >= 3
                        ? reviewMatching(String.join(" ", Arrays.copyOfRange(args, 2, args.length)))
                        : reviewNext();
            case "all":
                return reviewAll();
            default:
                return getHelp();
        }
    }

    private String reviewNext() {
        final PixelCheckFailure failure = failureManager.poll();
        if (failure == null) {
            return "No failures to check";
        }
        final ArcticDiffImages diffImages = new ArcticDiffImages(failure);
        try {
            return review(failure, diffImages, false);
        } catch (final OutOfMemoryError e) {
            // Skip the offending failure instead of letting the review session crash.
            log.error("Ran out of memory while processing {}; skipping it to preserve the review session",
                    failure.getFailureId(), e);
            failureManager.acceptResult(ArcticScFailureKeeper.Result.IGNORE, failure.getFailureId());
            return "Ran out of memory processing " + failure.getFailureId() + "; skipped";
        } catch (final Exception e) {
            e.printStackTrace();
            log.error("Error when processing {}, {}", failure, e);
            log.error("FailureId: {}", failure);
            log.error("FailureId.getTestId: {}", failure.getFailureId().getTestId());
            log.error("FailureId.getScope: {}", failure.getScope());
            log.error("FailureId.getSavedImagePath: {}", failure.getFailureId().getSavedImagePath());
            return "Error when processing " + failure + System.lineSeparator() + e.getMessage();
        } finally {
            // Free the per-alternative images now that the review is done, rather than waiting for GC.
            diffImages.release();
        }
    }

    private String review(final PixelCheckFailure failure, final ArcticDiffImages diffImages, final boolean batch)
            throws AbortReviewException {
        imgComparator.generateDiff(diffImages);
        ScreenCheckReview.Result result = reel.run(diffImages);
        switch (result) {
            case REJECT:
                failureManager.acceptResult(ArcticScFailureKeeper.Result.REJECT, failure.getFailureId());
                return String.format("%s rejected", failure.getFailureId());
            case ACCEPT:
                final boolean wasAdded = failureManager.acceptResult(ArcticScFailureKeeper.Result.ACCEPT,
                        failure.getFailureId());
                return String.format("%s %s", failure.getFailureId(), wasAdded ? "updated" : "failed to update");
            case ABORT:
                if (batch) {
                    throw new AbortReviewException("Run has been aborted");
                }
            case IGNORE:
                failureManager.acceptResult(ArcticScFailureKeeper.Result.IGNORE, failure.getFailureId());
                return String.format("%s ignored", failure.getFailureId());
            default:
                return "Something strange happened, unexpected ImageReel.Result";
        }
    }

    private String reviewAll() {
        PixelCheckFailure currentFailure;
        PixelCheckFailure nextFailure = failureManager.peek();
        if (nextFailure == null) {
            return "No failures to check";
        }
        PixelCheckFailure first = null;
        ArcticDiffImages nextDiffImages = new ArcticDiffImages(nextFailure);
        final StringBuilder sb = new StringBuilder();
        while ((currentFailure = failureManager.peek()) != null) {
            if (first == null) {
                first = currentFailure;
            } else if (currentFailure == first) {
                // We have done a full round, end
                return sb.toString();
            }
            currentFailure = failureManager.poll();
            ArcticDiffImages currentDiffImages = null;
            try {

                // State of the queue may have changed and what we polled is not what we peeked in the last cycle. This
                // means we will need to regenerate the ArcticDiffImages and call the generateDiff synchronously. This
                // will also guarantee we wait for the images to be completed if needed.
                currentDiffImages = currentFailure == nextFailure ? nextDiffImages
                        : new ArcticDiffImages(currentFailure);
                imgComparator.generateDiff(currentDiffImages);

                // Prepare the next set of images. Generating the diff eagerly in the background makes the review feel
                // snappier, but it also keeps a second full set of images in memory while the current one is being
                // reviewed. For failures with many alternatives that doubling can exhaust the heap, so only prefetch
                // in the background when the next failure is small; otherwise it is generated synchronously on the
                // next iteration, after the current images have been released.
                nextFailure = failureManager.peek();
                nextDiffImages = null;
                if (nextFailure != null) {
                    nextDiffImages = new ArcticDiffImages(nextFailure);
                    if (nextFailure.getSavedImagesPaths().size() <= ALTERNATIVE_PREFETCH_LIMIT) {
                        preProcess(nextDiffImages);
                    }
                }
                final String result = review(currentFailure, currentDiffImages, true);
                log.debug(result);
                sb.append(result).append(System.lineSeparator());
            } catch (final AbortReviewException e) {
                failureManager.acceptResult(ArcticScFailureKeeper.Result.IGNORE, currentFailure.getFailureId());
                return e.getMessage();
            } catch (final OutOfMemoryError e) {
                // Skip the offending failure instead of letting the whole review session crash, which would discard
                // the progress made on every other failure reviewed so far. The prefetched next set, if any, is left
                // for the garbage collector since a background task may still be populating it.
                nextDiffImages = null;
                nextFailure = null;
                log.error("Ran out of memory while processing {}; skipping it to preserve the review session",
                        currentFailure.getFailureId(), e);
                sb.append("Ran out of memory processing: ").append(currentFailure.getFailureId())
                        .append(" (skipped)").append(System.lineSeparator());
                failureManager.acceptResult(ArcticScFailureKeeper.Result.IGNORE, currentFailure.getFailureId());
            } catch (final Exception e) {
                log.error("Error when processing {}", currentFailure.getFailureId(), e);
                sb.append("Error when processing: ").append(currentFailure.getFailureId())
                        .append(System.lineSeparator()).append(e.getMessage());
                failureManager.acceptResult(ArcticScFailureKeeper.Result.IGNORE, currentFailure.getFailureId());
            } finally {
                // Free the current failure's per-alternative images before moving on to the next one.
                releaseQuietly(currentDiffImages);
            }
        }
        return sb.toString();
    }

    /**
     * Reviews only the failures whose identity matches the provided filter, leaving the rest of the queue untouched.
     * The filter is matched case-insensitively as a substring against each failure's test group/class/case and its
     * saved image path, so passing a test case name (or any distinguishing fragment) reviews just that test's
     * failure(s) instead of the whole queue. Non-matching failures are returned to the queue unchanged.
     * @param match Substring used to select which failures to review.
     * @return A summary of the reviewed failures, or a message if none matched.
     */
    private String reviewMatching(final String match) {
        // Bound the walk to the number of failures present when we start. Non-matches are re-queued (with a newer
        // timestamp, so they sort behind the not-yet-visited ones), which guarantees we visit each failure once and
        // the loop terminates even if every failure is skipped.
        int remaining = failureManager.getResults().size();
        final StringBuilder sb = new StringBuilder();
        boolean matched = false;
        PixelCheckFailure failure;
        while (remaining-- > 0 && (failure = failureManager.poll()) != null) {
            if (!matchesFailure(failure.getFailureId(), match)) {
                // Not a target: return it to the queue untouched and keep looking.
                failureManager.acceptResult(ArcticScFailureKeeper.Result.IGNORE, failure.getFailureId());
                continue;
            }
            matched = true;
            final ArcticDiffImages diffImages = new ArcticDiffImages(failure);
            try {
                final String result = review(failure, diffImages, true);
                log.debug(result);
                sb.append(result).append(System.lineSeparator());
            } catch (final AbortReviewException e) {
                failureManager.acceptResult(ArcticScFailureKeeper.Result.IGNORE, failure.getFailureId());
                sb.append(e.getMessage()).append(System.lineSeparator());
                break;
            } catch (final OutOfMemoryError e) {
                log.error("Ran out of memory while processing {}; skipping it to preserve the review session",
                        failure.getFailureId(), e);
                failureManager.acceptResult(ArcticScFailureKeeper.Result.IGNORE, failure.getFailureId());
                sb.append("Ran out of memory processing: ").append(failure.getFailureId())
                        .append(" (skipped)").append(System.lineSeparator());
            } catch (final Exception e) {
                log.error("Error when processing {}", failure.getFailureId(), e);
                failureManager.acceptResult(ArcticScFailureKeeper.Result.IGNORE, failure.getFailureId());
                sb.append("Error when processing: ").append(failure.getFailureId())
                        .append(System.lineSeparator()).append(e.getMessage()).append(System.lineSeparator());
            } finally {
                diffImages.release();
            }
        }
        if (!matched) {
            return "No failures match: " + match;
        }
        return sb.toString();
    }

    private static boolean matchesFailure(final FailureId failureId, final String match) {
        final TestId testId = failureId.getTestId();
        final String haystack = (testId.getTestGroup() + "/" + testId.getTestClass() + "/" + testId.getTestCase()
                + " " + failureId.getSavedImagePath()).toLowerCase(Locale.ROOT);
        return haystack.contains(match.toLowerCase(Locale.ROOT));
    }

    private void preProcess(final ArcticDiffImages diffImages) {
        ForkJoinPool.commonPool().execute(() -> imgComparator.generateDiff(diffImages));
    }

    private static void releaseQuietly(final ArcticDiffImages diffImages) {
        if (diffImages != null) {
            diffImages.release();
        }
    }

    private String clear() {
        failureManager.clear();
        return "ScreenCheck failures cleared";
    }

    private String list() {
        return failureManager.getResults().stream()
                .map(ArcticResultTuple::getValue)
                .map(ScCommand::describeFailure)
                .collect(Collectors.joining(System.lineSeparator()));
    }

    private static String describeFailure(final PixelCheckFailure failure) {
        final FailureId failureId = failure.getFailureId();
        final TestId testId = failureId.getTestId();
        return String.format("%s/%s/%s\t[%s]\t%s", testId.getTestGroup(), testId.getTestClass(),
                testId.getTestCase(), failureId.getScope(), failure.getCurrentImageFullPath());
    }

    @Override
    public String[] getCommandLine() {
        return COMMAND_LINE;
    }

    @Override
    public String getHelp() {
        return getDescription() + System.lineSeparator()
                + "Usage:" + System.lineSeparator()
                + String.format("  %s [SUBCOMMAND]", String.join(" ", COMMAND_LINE))
                + System.lineSeparator() + System.lineSeparator()
                + "SUBCOMMAND:" + System.lineSeparator()
                + String.format("  %-20s%s", "list",
                        "List failures: group/class/case [scope] image") + System.lineSeparator()
                + String.format("  %-20s%s", "clear", "Clear ScreenCheck failures stores") + System.lineSeparator()
                + String.format("  %-20s%s", "review [MATCH]",
                        "Review the next failure, or every failure matching MATCH (substring of the list output)")
                + System.lineSeparator()
                + String.format("  %-20s%s", "all", "Review all the ScreenCheck failures");
    }

    @Override
    public String getDescription() {
        return "Last failed screen check operations";
    }

    @Override
    public boolean isLocal() {
        return false;
    }

    private static final class AbortReviewException extends Exception {
        private AbortReviewException(final String msg) {
            super(msg);
        }
    }
}
