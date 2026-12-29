package zed.rainxch.githubstore.model

import kotlinx.serialization.Serializable

// The day's apps for the feed that is ranked on the device.
@Serializable
data class FeedCandidatesResponse(
    val items: List<FeedCandidate>,
    val generatedAt: String,
    // UTC date the list was drawn for, as in FeedResponse.
    val rotation: String,
)

@Serializable
data class FeedCandidate(
    val repo: RepoResponse,
    // See feed/FeedCandidatePicker for what the three scores mean.
    val quality: Double,
    val rising: Double,
    val fresh: Double,
)

// Topics of every good app by repo id, so the app can describe the ones a person
// already has. The whole list, because asking for a few ids would tell us which.
@Serializable
data class FeedTopicsResponse(
    val topics: Map<Long, List<String>>,
    val generatedAt: String,
)
