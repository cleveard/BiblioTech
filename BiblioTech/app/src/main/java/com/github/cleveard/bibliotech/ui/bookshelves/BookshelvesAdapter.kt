package com.github.cleveard.bibliotech.ui.bookshelves

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.github.cleveard.bibliotech.R
import com.github.cleveard.bibliotech.db.BookshelfAndTag
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal abstract class BookshelvesAdapter(private val scope: CoroutineScope) :
    ListAdapter<Map<Long, BookshelfAndTag>, BookshelvesAdapter.ViewHolder>(DIFF_CALLBACK) {

    companion object {
        /**
         * Comparisons for shelves
         */
        val DIFF_CALLBACK =
            object: DiffUtil.ItemCallback<Map<Long, BookshelfAndTag>>() {
                override fun areItemsTheSame(
                    oldShelf: Map<Long, BookshelfAndTag>, newShelf: Map<Long, BookshelfAndTag>
                ): Boolean {
                    // User properties may have changed if reloaded from the DB, but ID is fixed
                    return oldShelf.keys == newShelf.keys
                }
                @SuppressLint("DiffUtilEquals")
                override fun areContentsTheSame(
                    oldShelf: Map<Long, BookshelfAndTag>, newShelf: Map<Long, BookshelfAndTag>
                ): Boolean {
                    // NOTE: if you use equals, your object must properly override Object#equals()
                    // Incorrectly returning false here will result in too many animations.
                    return oldShelf == newShelf
                }
            }
    }

    /**
     * Toggle the tag link for a bookshelf
     */
    abstract suspend fun toggleTagAndBookshelfLink(shelves: Map<Long, BookshelfAndTag>): Boolean

    /**
     * Process a refresh clicked button press
     */
    abstract suspend fun onRefreshClicked(shelves: Map<Long, BookshelfAndTag>, button: MaterialButton)

    /**
     * ViewHolder for the adapter.
     */
    internal class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        /** The bookshelf displayed in the view */
        var shelves: Map<Long, BookshelfAndTag>? = null
    }

    /**
     * @inheritDoc
     */
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val context = parent.context
        val inflater = LayoutInflater.from(context)

        // Inflate the custom layout
        val contentView: View = inflater.inflate(R.layout.bookshelf_content, parent, false)
        val holder = ViewHolder(contentView)

        return holder
    }

    /**
     * @inheritDoc
     */
    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val shelves = getItem(position)
        holder.shelves = shelves
        val shelf = shelves?.values?.firstOrNull()

        fun goneOrVisible(id: Int, value: String?) {
            holder.itemView.findViewById<TextView>(id).let {
                if (value.isNullOrEmpty())
                    it.visibility = View.GONE
                else {
                    it.visibility = View.VISIBLE
                    it.text = value
                }
            }
        }
        // Set the name of the tag
        goneOrVisible(R.id.bookshelf_title, shelf?.bookshelf?.title)
        // Set the description.
        goneOrVisible(R.id.bookshelf_description, shelf?.bookshelf?.description)
        // Set the self link
        goneOrVisible(R.id.bookshelf_self_link, shelf?.bookshelf?.selfLink)
        // Note whether this shelf is linked to a tag
        holder.itemView.findViewById<MaterialButton>(R.id.linked).let<MaterialButton, Unit> { button ->
            button.isChecked = shelf?.tag != null
            button.setOnClickListener {
                holder.shelves?.let { shelf ->
                    scope.launch {
                        if (toggleTagAndBookshelfLink(shelves)) {
                            button.isChecked = shelf.values.first().tag != null
                            notifyItemChanged(holder.bindingAdapterPosition)
                        }
                    }
                }
            }
        }
        // Action to refresh the shelf and volumes
        holder.itemView.findViewById<MaterialButton>(R.id.refresh_shelf).let<MaterialButton, Unit> { button ->
            button.setOnClickListener {
                holder.shelves?.let { shelf ->
                    scope.launch {
                        onRefreshClicked(shelf, button)
                        notifyItemChanged(holder.bindingAdapterPosition)
                    }
                }
            }
        }
    }

    override fun onViewRecycled(holder: ViewHolder) {
        // When view is recycled, clear the click listeners.
        holder.itemView.findViewById<MaterialButton>(R.id.refresh_shelf).setOnClickListener(null)
        holder.itemView.findViewById<MaterialButton>(R.id.linked).setOnClickListener(null)
    }
}
