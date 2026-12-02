package com.example.demo.model.service;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet; // 13주차 추가 : 연습문제 ①
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException; // 13주차 추가
import com.example.demo.model.dto.Notification;
import com.example.demo.model.dto.SeatMessage;
import com.example.demo.model.domain.Enrollment;
import com.example.demo.model.domain.Member;
import com.example.demo.model.domain.Post;
import com.example.demo.model.repository.EnrollmentRepository;
import com.example.demo.model.repository.MemberRepository;
import com.example.demo.model.repository.PostRepository;

@Service // [11주차] 단계 4 : 신청 서비스
public class EnrollmentService {
    @Autowired
    private EnrollmentRepository enrollmentRepository;
    @Autowired
    private PostRepository postRepository;
    @Autowired
    private MemberRepository memberRepository;
    @Autowired // [12주차] 실시간 메시지
    private ApplicationEventPublisher eventPublisher; // [12주차] 단계 3 : 이벤트 발행 (보내는 건 커밋 뒤에 RealtimeNotifier 가)

    // 내 신청 내역
    public List<Enrollment> findMine(String username) {
        return enrollmentRepository.findByMember_UsernameOrderByIdDesc(username);
    }

    // [연습문제 1] 신청 취소 : 신청 내역 삭제 + 신청 인원 - 1 (한 트랜잭션, 본인 신청만)
    @Transactional
    public void cancel(String username, Long enrollmentId) {
        Enrollment enrollment = enrollmentRepository.findById(enrollmentId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "신청 내역이 존재하지 않습니다."));
        if (!enrollment.getMember().getUsername().equals(username)) {
            throw new AccessDeniedException("본인의 신청만 취소할 수 있습니다."); // 남의 것은 403
        }
        Post post = enrollment.getPost();
        enrollmentRepository.delete(enrollment); // DELETE
        post.setAppliedCount(post.getAppliedCount() - 1); // save() 없이 변경 감지로 UPDATE
        eventPublisher.publishEvent(SeatMessage.from(post)); // 12주차 추가 : 연습문제 ① : 취소로 늘어난 남은 자리를 실시간으로 (커밋 뒤 전송)
        String writer = post.getAuthor().getUsername();
        if (!writer.equals(username)) { // 12주차 추가 : 연습문제 ① : 모집글 쓴 사람에게 취소 알림 (내 글이면 생략)
            eventPublisher.publishEvent(new Notification(writer,
                enrollment.getMember().getName() + "님이 '" + post.getTitle() + "' 신청을 취소했습니다. ("
                + post.getAppliedCount() + "/" + post.getCapacity() + ")", post.getId()));
        }
    }

    // 단계 4 : 바구니의 모집글을 한 번에 신청 확정
    @Transactional // 단계 5 : 하나라도 실패하면 모두 취소 (롤백)
    public int confirm(String username, Collection<Long> postIds) {
        if (postIds.isEmpty()) {
            throw new IllegalStateException("바구니가 비어 있습니다.");
        }
        Member member = memberRepository.findByUsername(username)
            .orElseThrow(() -> new IllegalStateException("회원이 존재하지 않습니다."));
        // for (Long postId : postIds) {
        for (Long postId : new TreeSet<>(postIds)) { // 13주차 추가 : 연습문제 ① : 번호 순으로 정렬해서 모두 같은 순서로 잠근다 (교착 상태 방지)
            // Post post = postRepository.findById(postId)
            Post post = postRepository.findByIdForUpdate(postId) // 13주차 추가 : 단계 3 : 잠그고 읽는다 (다른 신청은 줄 서서 기다린다)
                .orElseThrow(() -> new IllegalStateException("삭제된 모집글이 바구니에 있습니다."));
            if (!post.isRecruit()) { // 13주차 추가 : 단계 1 : API 는 화면(담기 버튼)을 거치지 않는다 → 서버에서 다시 검사
                throw new IllegalStateException("모집글이 아닙니다 : " + post.getTitle());
            }
            if (enrollmentRepository.existsByMemberAndPost(member, post)) {
                throw new IllegalStateException("이미 신청한 모집글입니다 : " + post.getTitle());
            }
            if (post.isFull()) { // 담을 때는 자리가 있었지만, 그사이 마감됐을 수 있다
                // throw new IllegalStateException("정원이 마감되었습니다.");
                throw new IllegalStateException("정원이 마감되었습니다 : " + post.getTitle()); // 13주차 추가 : PDF 와 같게 제목 포함
            }
            Enrollment enrollment = new Enrollment();
            enrollment.setMember(member);
            enrollment.setPost(post);
            enrollment.setCreatedAt(LocalDateTime.now());
            // enrollmentRepository.save(enrollment); // ① INSERT 신청 내역
            try { // 13주차 추가 : 단계 4 : UNIQUE 위반 = 같은 신청이 동시에 들어왔다
                enrollmentRepository.save(enrollment); // ① INSERT 신청 내역
            } catch (DataIntegrityViolationException e) {
                throw new IllegalStateException("이미 신청한 모집글입니다 : " + post.getTitle());
            }

            post.setAppliedCount(post.getAppliedCount() + 1);
            postRepository.save(post); // ② UPDATE 신청 인원 + 1 (남은 자리 - 1)
            eventPublisher.publishEvent(SeatMessage.from(post)); // [12주차] 단계 3 : 이벤트만 던진다 (커밋되면 RealtimeNotifier 가 보낸다)

            String writer = post.getAuthor().getUsername();
            if (!writer.equals(username)) { // [12주차] 단계 4 : 모집글 쓴 사람에게 알림 (내 글에 내가 신청하면 생략)
                eventPublisher.publishEvent(new Notification(writer,
                    member.getName() + "님이 '" + post.getTitle() + "' 에 신청했습니다. ("
                    + post.getAppliedCount() + "/" + post.getCapacity() + ")", post.getId()));
            }
        }
        return postIds.size();
    }
}