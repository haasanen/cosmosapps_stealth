package com.cosmos.unreddit.ui.search

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.cosmos.unreddit.databinding.ItemSearchSuggestionBinding

/**
 * Dropdown rows for search-as-you-type (2.5.128). Communities first (the
 * auto-complete half: tap opens the subreddit directly), then top posts (the
 * "possible answers" half: tap opens the post + comments). Row order and
 * grouping are decided by Suggestions.items(); this adapter just renders it.
 */
class SuggestionAdapter(
    private val onCommunityClick: (String) -> Unit,
    private val onPostClick: (PostSuggestion) -> Unit
) : ListAdapter<SuggestionItem, SuggestionAdapter.ViewHolder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
        ViewHolder(
            ItemSearchSuggestionBinding.inflate(
                LayoutInflater.from(parent.context), parent, false
            )
        )

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ViewHolder(
        private val binding: ItemSearchSuggestionBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: SuggestionItem) = with(binding) {
            when (item) {
                is SuggestionItem.Community -> {
                    suggestionTitle.text = item.name
                    suggestionInfo.setText(com.cosmos.unreddit.R.string.suggestion_community_info)
                    root.setOnClickListener { onCommunityClick(item.name) }
                }
                is SuggestionItem.Post -> {
                    suggestionTitle.text = item.post.title
                    suggestionInfo.text = item.post.subreddit
                    root.setOnClickListener { onPostClick(item.post) }
                }
            }
        }
    }

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<SuggestionItem>() {
            override fun areItemsTheSame(oldItem: SuggestionItem, newItem: SuggestionItem) =
                when {
                    oldItem is SuggestionItem.Community && newItem is SuggestionItem.Community ->
                        oldItem.name == newItem.name
                    oldItem is SuggestionItem.Post && newItem is SuggestionItem.Post ->
                        oldItem.post.id == newItem.post.id
                    else -> false
                }

            override fun areContentsTheSame(oldItem: SuggestionItem, newItem: SuggestionItem) =
                oldItem == newItem
        }
    }
}
