package com.stepstack.app.data

import android.util.Log
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.auth.EmailAuthProvider
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.tasks.await
import java.time.LocalDate

fun DocumentSnapshot.toFirestoreUserSafe(): FirestoreUser? {
    if (!exists()) return null
    return try {
        val docId = id
        val rawUid = getString("uid")
        val uidVal = if (!rawUid.isNullOrBlank()) rawUid else docId

        val rawUsername = getString("username")
        val rawEmail = getString("email")
        val usernameVal = when {
            !rawUsername.isNullOrBlank() -> rawUsername
            !rawEmail.isNullOrBlank() -> rawEmail.split("@").firstOrNull() ?: "athlete"
            else -> "athlete"
        }

        val rawName = getString("displayName") ?: getString("name")
        val displayNameVal = when {
            !rawName.isNullOrBlank() -> rawName
            else -> usernameVal.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        }

        val avatarUrlVal = getString("avatarUrl") ?: getString("photoUrl") ?: ""

        val stepsVal = (get("lastSyncedStepCount") as? Number)?.toInt()
            ?: (get("steps") as? Number)?.toInt()
            ?: 0

        val lastSyncedVal = (get("lastSyncedAt") as? Number)?.toLong() ?: 0L

        FirestoreUser(
            uid = uidVal,
            username = usernameVal,
            displayName = displayNameVal,
            avatarUrl = avatarUrlVal,
            lastSyncedStepCount = stepsVal,
            lastSyncedAt = lastSyncedVal
        )
    } catch (e: Exception) {
        Log.e("FirebaseManager", "Error parsing FirestoreUser from document ${this.id}", e)
        null
    }
}

object FirebaseManager {

    private val auth: FirebaseAuth get() = FirebaseAuth.getInstance()
    private val rtdb: FirebaseDatabase get() = FirebaseDatabase.getInstance("https://stepstack-ee074-default-rtdb.asia-southeast1.firebasedatabase.app")
    private val firestore: FirebaseFirestore get() = FirebaseFirestore.getInstance()

    val currentUser get() = auth.currentUser

    /** Uid of the signed-in ACCOUNT. Anonymous sessions never count (demo mode uses no Firebase). */
    val userId get() = currentUser?.takeIf { !it.isAnonymous }?.uid

    fun isUserLoggedIn(): Boolean = userId != null

    /**
     * Older builds silently signed demo users in anonymously, which made them look "logged in"
     * and let them read every user document. Drop any such leftover session.
     */
    fun clearAnonymousSession() {
        if (auth.currentUser?.isAnonymous == true) auth.signOut()
    }

    // region Realtime Database (Existing)
    suspend fun saveUser(user: User) {
        val id = userId ?: return
        try {
            val userMap = mapOf(
                "name" to user.name,
                "email" to user.email,
                "photoUrl" to user.photoUrl,
                "goal" to user.goal.name,
                "activityLevel" to user.activityLevel.name,
                "equipment" to user.equipment.name,
                "difficultyLevel" to user.difficultyLevel.name,
                "weight" to user.weight,
                "height" to user.height,
            )
            rtdb.getReference("users").child(id).setValue(userMap).await()
            
            // Also sync to Firestore as requested for competition
            syncUserToFirestore(user)
        } catch (e: Exception) {
            Log.e("FirebaseManager", "Error saving user", e)
        }
    }

    suspend fun fetchUser(): User? {
        val id = userId ?: return null
        return try {
            val snapshot = rtdb.getReference("users").child(id).get().await()
            if (snapshot.exists()) {
                val map = (snapshot.value as? Map<*, *>) ?: return null
                User(
                    name = map["name"] as? String ?: "",
                    email = map["email"] as? String ?: "",
                    photoUrl = map["photoUrl"] as? String ?: "",
                    goal = GoalType.valueOf(map["goal"] as? String ?: GoalType.GENERAL_HEALTH.name),
                    activityLevel = ActivityLevel.valueOf(map["activityLevel"] as? String ?: ActivityLevel.LIGHT.name),
                    equipment = Equipment.valueOf(map["equipment"] as? String ?: Equipment.NONE.name),
                    difficultyLevel = Difficulty.valueOf(map["difficultyLevel"] as? String ?: Difficulty.BEGINNER.name),
                    weight = (map["weight"] as? Number)?.toFloat() ?: 70f,
                    height = (map["height"] as? Number)?.toFloat() ?: 170f
                )
            } else null
        } catch (e: Exception) {
            Log.e("FirebaseManager", "Error fetching user", e)
            null
        }
    }

    suspend fun syncActivity(activity: DailyActivity) {
        val id = userId ?: return
        try {
            val actMap = mapOf(
                "steps" to activity.steps,
                "workoutMinutes" to activity.workoutMinutes,
                "goalForDay" to activity.goalForDay,
                "caloriesBurned" to activity.caloriesBurned,
                "distanceMeters" to activity.distanceMeters,
            )
            rtdb.getReference("activity").child(id).child(activity.epochDay.toString()).setValue(actMap).await()
            
            // Sync to Firestore for Competition feature
            syncDailyStepsToFirestore(activity)
        } catch (e: Exception) {
            Log.e("FirebaseManager", "Error syncing activity", e)
        }
    }

    suspend fun saveWorkoutSession(session: WorkoutSession) {
        val id = userId ?: return
        try {
            val sessionMap = mapOf(
                "workoutId" to session.workoutId,
                "workoutName" to session.workoutName,
                "dateEpochDay" to session.dateEpochDay,
                "durationActualMin" to session.durationActualMin,
                "completedPercent" to session.completedPercent,
                "exercisesCompleted" to session.exercisesCompleted,
                "caloriesBurned" to session.caloriesBurned,
                "startTimeMillis" to session.startTimeMillis
            )
            rtdb.getReference("sessions").child(id).push().setValue(sessionMap).await()
        } catch (e: Exception) {
            Log.e("FirebaseManager", "Error saving session", e)
        }
    }
    // endregion

    // region Firestore Competition Feature
    
    private suspend fun syncUserToFirestore(user: User) {
        val id = userId ?: return
        try {
            val displayName = user.name.ifBlank { "Athlete" }
            // Public handle comes from the display name, never from the email address: this
            // document is readable by every signed-in user and "@handle" is shown in the app.
            val username = displayName.lowercase().filter { it.isLetterOrDigit() }.ifBlank { "athlete" }
            val firestoreUser = mutableMapOf<String, Any>(
                "uid" to id,
                "username" to username,
                "usernameLower" to username,
                "displayName" to displayName,
                "displayNameLower" to displayName.lowercase(),
                "avatarUrl" to user.photoUrl,
                // Body weight is private. Older builds published it here; remove it.
                "weight" to FieldValue.delete(),
                "lastSyncedAt" to System.currentTimeMillis()
            )
            firestore.collection("users").document(id)
                .set(firestoreUser, SetOptions.merge())
                .await()
        } catch (e: Exception) {
            Log.e("FirebaseManager", "Error syncing user to firestore", e)
        }
    }

    suspend fun updateFcmToken(token: String) {
        val id = userId ?: return
        try {
            // Private sub-document (owner-only by rules); the public users doc is world-readable.
            firestore.collection("users").document(id)
                .collection("private").document("profile")
                .set(mapOf("fcmToken" to token), SetOptions.merge())
                .await()
        } catch (e: Exception) {
            Log.e("FirebaseManager", "Error updating FCM token", e)
        }
    }

    private suspend fun syncDailyStepsToFirestore(activity: DailyActivity) {
        val id = userId ?: return
        try {
            val dateString = LocalDate.ofEpochDay(activity.epochDay).toString()
            val dailyStepsMap = mapOf(
                "userId" to id,
                "date" to dateString,
                "epochDay" to activity.epochDay,
                "stepCount" to activity.steps,
                "updatedAt" to System.currentTimeMillis()
            )
            
            firestore.collection("dailySteps").document("${id}_${activity.epochDay}")
                .set(dailyStepsMap, SetOptions.merge())
                .await()
                
            val userStepData = mapOf(
                "lastSyncedStepCount" to activity.steps,
                "lastSyncedAt" to System.currentTimeMillis()
            )
            firestore.collection("users").document(id)
                .set(userStepData, SetOptions.merge())
                .await()
        } catch (e: Exception) {
            Log.e("FirebaseManager", "Error syncing daily steps to firestore", e)
        }
    }

    suspend fun searchUsers(query: String): List<FirestoreUser> {
        if (!isUserLoggedIn()) return emptyList()
        return try {
            val q = query.trim().lowercase()
            if (q.isBlank()) return emptyList()

            // Server-side prefix search on the lowercase fields (cheap and scales).
            suspend fun prefix(field: String) = firestore.collection("users")
                .orderBy(field)
                .startAt(q)
                .endAt(q + "\uf8ff")
                .limit(20)
                .get()
                .await()
                .documents
                .mapNotNull { it.toFirestoreUserSafe() }

            val byPrefix = (prefix("usernameLower") + prefix("displayNameLower")).distinctBy { it.uid }
            if (byPrefix.isNotEmpty()) return byPrefix.filter { it.uid != userId }

            // Accounts created before the lowercase fields existed: bounded client-side fallback.
            firestore.collection("users").limit(100).get().await().documents
                .mapNotNull { it.toFirestoreUserSafe() }
                .filter { it.uid != userId && (it.displayName.lowercase().contains(q) || it.username.lowercase().contains(q)) }
        } catch (e: Exception) {
            Log.e("FirebaseManager", "Error searching users", e)
            emptyList()
        }
    }

    suspend fun sendFriendRequest(friendId: String) {
        val id = userId ?: return
        if (id == friendId) return
        try {
            val friendship = Friendship(userId = id, friendId = friendId, status = FriendshipStatus.PENDING)
            firestore.collection("friendships").document("${id}_${friendId}").set(friendship).await()
        } catch (e: Exception) {
            Log.e("FirebaseManager", "Error sending friend request", e)
        }
    }

    suspend fun acceptFriendRequest(friendId: String) {
        val id = userId ?: return
        try {
            // Requests are stored as "<sender>_<receiver>". Only the RECEIVER may accept, so the
            // document is always "<friendId>_<me>". (The old fallback to "<me>_<friendId>" let a
            // sender accept their own request.)
            firestore.collection("friendships").document("${friendId}_${id}")
                .update("status", FriendshipStatus.ACCEPTED.name, "updatedAt", System.currentTimeMillis())
                .await()
        } catch (e: Exception) {
            Log.e("FirebaseManager", "Error accepting friend request", e)
        }
    }

    suspend fun declineFriendRequest(friendId: String) {
        val id = userId ?: return
        try {
            val docRef1 = firestore.collection("friendships").document("${friendId}_${id}")
            val docRef2 = firestore.collection("friendships").document("${id}_${friendId}")
            
            val snap1 = docRef1.get().await()
            if (snap1.exists()) {
                docRef1.delete().await()
            } else {
                docRef2.delete().await()
            }
        } catch (e: Exception) {
            Log.e("FirebaseManager", "Error declining friend request", e)
        }
    }

    suspend fun getFriendshipStatus(otherUid: String): FriendshipStatus? {
        val id = userId ?: return null
        return try {
            val snap1 = firestore.collection("friendships").document("${id}_${otherUid}").get().await()
            if (snap1.exists()) {
                return FriendshipStatus.valueOf(snap1.getString("status") ?: FriendshipStatus.PENDING.name)
            }
            val snap2 = firestore.collection("friendships").document("${otherUid}_${id}").get().await()
            if (snap2.exists()) {
                return FriendshipStatus.valueOf(snap2.getString("status") ?: FriendshipStatus.PENDING.name)
            }
            null
        } catch (e: Exception) {
            Log.e("FirebaseManager", "Error getting friendship status", e)
            null
        }
    }

    suspend fun getPendingFriendRequests(): List<FirestoreUser> {
        val id = userId ?: return emptyList()
        return try {
            val snapshot = firestore.collection("friendships")
                .whereEqualTo("friendId", id)
                .whereEqualTo("status", FriendshipStatus.PENDING.name)
                .get().await()
            
            val requesterIds = snapshot.documents.mapNotNull { it.getString("userId") }
            if (requesterIds.isEmpty()) return emptyList()
            
            requesterIds.mapNotNull { reqId ->
                getFirestoreUser(reqId)
            }
        } catch (e: Exception) {
            Log.e("FirebaseManager", "Error getting pending friend requests", e)
            emptyList()
        }
    }

    suspend fun getFriends(): List<FirestoreUser> {
        val id = userId ?: return emptyList()
        return try {
            val sent = firestore.collection("friendships")
                .whereEqualTo("userId", id)
                .whereEqualTo("status", FriendshipStatus.ACCEPTED.name)
                .get().await()
            
            val received = firestore.collection("friendships")
                .whereEqualTo("friendId", id)
                .whereEqualTo("status", FriendshipStatus.ACCEPTED.name)
                .get().await()
                
            val friendIds = (sent.documents.mapNotNull { it.getString("friendId") } + 
                             received.documents.mapNotNull { it.getString("userId") }).distinct()
            
            if (friendIds.isEmpty()) return emptyList()
            
            friendIds.mapNotNull { fId ->
                getFirestoreUser(fId)
            }
        } catch (e: Exception) {
            Log.e("FirebaseManager", "Error getting friends", e)
            emptyList()
        }
    }

    suspend fun getAllUsers(limit: Long = 50): List<FirestoreUser> {
        // Signed-out / demo users never touch Firestore (this used to sign them in anonymously).
        if (!isUserLoggedIn()) return emptyList()
        val userMap = mutableMapOf<String, FirestoreUser>()

        try {
            val firestoreSnapshot = firestore.collection("users").limit(limit).get().await()
            for (doc in firestoreSnapshot.documents) {
                val u = doc.toFirestoreUserSafe() ?: continue
                userMap[u.uid] = u
            }
        } catch (e: Exception) {
            Log.e("FirebaseManager", "Error fetching firestore users", e)
        }

        return userMap.values.sortedByDescending { it.lastSyncedStepCount }
    }

    suspend fun getFirestoreUser(uid: String): FirestoreUser? {
        if (uid.isBlank()) return null
        return try {
            val doc = firestore.collection("users").document(uid).get().await()
            if (doc.exists()) doc.toFirestoreUserSafe() else null
        } catch (e: Exception) {
            Log.e("FirebaseManager", "Error fetching firestore user", e)
            null
        }
    }

    suspend fun getUserAchievements(uid: String): List<Achievement> {
        return emptyList()
    }

    suspend fun createChallenge(challenge: Challenge, participantIds: List<String>) {
        val id = userId ?: return
        try {
            val docId = challenge.id.ifBlank { firestore.collection("challenges").document().id }
            val challengeRef = firestore.collection("challenges").document(docId)
            val allParticipantIds = (participantIds + id).distinct()
            
            val challengeMap = mapOf(
                "id" to docId,
                "title" to challenge.title,
                "type" to challenge.type.name,
                "visibility" to challenge.visibility.name,
                "imageUrl" to challenge.imageUrl,
                "createdBy" to id,
                "startDate" to challenge.startDate,
                "endDate" to challenge.endDate,
                "dailyGoalTarget" to challenge.dailyGoalTarget,
                "status" to ChallengeStatus.ACTIVE.name,
                "participantIds" to allParticipantIds
            )
            
            challengeRef.set(challengeMap).await()
            
            allParticipantIds.forEach { pId ->
                val participant = ChallengeParticipant(
                    challengeId = docId,
                    userId = pId,
                    status = if (pId == id) ParticipantStatus.ACCEPTED else ParticipantStatus.INVITED
                )
                challengeRef.collection("participants").document(pId).set(participant).await()
            }
        } catch (e: Exception) {
            Log.e("FirebaseManager", "Error creating challenge", e)
        }
    }

    suspend fun getActiveChallenges(): List<Challenge> {
        val id = userId
        return try {
            val participating = if (id != null) {
                firestore.collection("challenges")
                    .whereArrayContains("participantIds", id)
                    .whereEqualTo("status", ChallengeStatus.ACTIVE.name)
                    .get().await().toObjects(Challenge::class.java)
            } else emptyList()
                
            val community = firestore.collection("challenges")
                .whereEqualTo("visibility", ChallengeVisibility.COMMUNITY.name)
                .whereEqualTo("status", ChallengeStatus.ACTIVE.name)
                .get().await().toObjects(Challenge::class.java)
            
            val all = (participating + community).distinctBy { it.id }
            
            val now = System.currentTimeMillis()
            all.filter { it.endDate > now || it.endDate == 0L }
        } catch (e: Exception) {
            Log.e("FirebaseManager", "Error getting active challenges", e)
            emptyList()
        }
    }

    suspend fun deleteChallenge(challengeId: String) {
        ChallengeRepository.delete(challengeId)
    }

    suspend fun getChallengeParticipants(challengeId: String): List<ChallengeParticipant> {
        return try {
            firestore.collection("challenges").document(challengeId)
                .collection("participants").get().await()
                .toObjects(ChallengeParticipant::class.java)
        } catch (e: Exception) {
            Log.e("FirebaseManager", "Error getting challenge participants", e)
            emptyList()
        }
    }

    suspend fun getChallenge(challengeId: String): Challenge? {
        return try {
            firestore.collection("challenges").document(challengeId).get().await()
                .toObject(Challenge::class.java)
        } catch (e: Exception) {
            Log.e("FirebaseManager", "Error getting challenge", e)
            null
        }
    }

    suspend fun joinChallenge(challengeId: String) {
        val c = getChallenge(challengeId)
        if (c != null) {
            ChallengeRepository.join(c, wasInvited = false)
        }
    }

    suspend fun joinChallenge(challenge: Challenge, wasInvited: Boolean = false) {
        ChallengeRepository.join(challenge, wasInvited)
    }

    // endregion

    fun logout() {
        auth.signOut()
    }

    /** True if the signed-in account uses email + password (otherwise it is a Google account). */
    fun usesPasswordSignIn(): Boolean =
        currentUser?.providerData?.any { it.providerId == EmailAuthProvider.PROVIDER_ID } == true

    /**
     * Permanently deletes the account and its cloud data (required by Google Play).
     *
     * Re-authenticates FIRST: if that fails nothing has been deleted. Pass [password] for email
     * accounts or a fresh [googleIdToken] for Google accounts. Returns null on success, or a
     * user-readable error message.
     *
     * Not deleted: challenges the user created (other people may still be taking part). Their own
     * participant rows are removed.
     */
    suspend fun deleteAccount(password: String?, googleIdToken: String?): String? {
        val user = currentUser?.takeIf { !it.isAnonymous } ?: return "You are not signed in."
        val uid = user.uid
        return try {
            val credential = when {
                usesPasswordSignIn() -> {
                    val email = user.email ?: return "This account has no email address."
                    if (password.isNullOrBlank()) return "Enter your password to confirm."
                    EmailAuthProvider.getCredential(email, password)
                }
                googleIdToken != null -> GoogleAuthProvider.getCredential(googleIdToken, null)
                else -> return "Please confirm with your Google account."
            }
            user.reauthenticate(credential).await()

            suspend fun deleteAll(docs: List<DocumentSnapshot>) = docs.forEach { it.reference.delete().await() }

            deleteAll(firestore.collection("dailySteps").whereEqualTo("userId", uid).get().await().documents)
            deleteAll(firestore.collection("friendships").whereEqualTo("userId", uid).get().await().documents)
            deleteAll(firestore.collection("friendships").whereEqualTo("friendId", uid).get().await().documents)

            // Leave every challenge: remove my participant row and my entry in participantIds is left
            // (rules only allow adding), so just drop the row that holds my progress.
            firestore.collection("challenges").whereArrayContains("participantIds", uid).get().await()
                .documents.forEach { c ->
                    try {
                        c.reference.collection("participants").document(uid).delete().await()
                    } catch (e: Exception) {
                        Log.w("FirebaseManager", "Could not remove participant row for ${c.id}", e)
                    }
                }

            firestore.collection("users").document(uid).collection("private").document("profile").delete().await()
            firestore.collection("users").document(uid).delete().await()

            for (node in listOf("users", "activity", "sessions")) {
                try { rtdb.getReference(node).child(uid).removeValue().await() } catch (e: Exception) {
                    Log.w("FirebaseManager", "Could not clear RTDB $node", e)
                }
            }

            user.delete().await()
            null
        } catch (e: com.google.firebase.auth.FirebaseAuthInvalidCredentialsException) {
            "Wrong password. Nothing was deleted."
        } catch (e: Exception) {
            Log.e("FirebaseManager", "Error deleting account", e)
            e.localizedMessage ?: "Couldn't delete the account. Please try again."
        }
    }
}
