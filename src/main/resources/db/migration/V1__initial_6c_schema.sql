-- Hibernate 6.4.10.Final PostgreSQL schema exported from 6C (6aa93bd).
create table Answer (iscorrect boolean, id bigserial not null, question_id bigint, text varchar(255), primary key (id));
create table app_users (createdAt timestamp(6) with time zone not null, id bigserial not null, email varchar(254) not null, displayName varchar(255) not null, googleSubject varchar(255) unique, passwordHash varchar(255), role varchar(255) not null check (role in ('USER','ADMIN')), primary key (id), constraint uq_app_users_email unique (email));
create table Category (id bigserial not null, name varchar(255), primary key (id));
create table Contestant (id serial not null, username varchar(255), primary key (id));
create table ContestantQuizSession (answeredCurrentQuestion boolean not null, contestant_id integer, id serial not null, quizSession_id integer, score integer not null, answerElapsedMillis bigint, selectedAnswerId bigint, participantToken varchar(255) unique, primary key (id));
create table Question (category_id bigint, id bigserial not null, difficulty varchar(255) check (difficulty in ('VERY_EASY','EASY','MEDIUM','HARD','VERY_HARD')), text varchar(255), primary key (id));
create table QuizSession (currentQuestionIndex integer not null, finished boolean not null, hostContestantId integer, id serial not null, numberOfQuestions integer not null, roomCode varchar(4) unique, category_id bigint, difficulty varchar(255) check (difficulty in ('VERY_EASY','EASY','MEDIUM','HARD','VERY_HARD')), phase varchar(255) check (phase in ('LOBBY','QUESTION','RESULT','FINISHED')), scoringMode varchar(255) check (scoringMode in ('CLASSIC','SPEED_BONUS')), primary key (id));
create table QuizSession_Question (QuizSession_id integer not null, questions_ORDER integer not null, questions_id bigint not null, primary key (QuizSession_id, questions_ORDER));
create table refresh_sessions (createdAt timestamp(6) with time zone not null, expiresAt timestamp(6) with time zone not null, user_id bigint not null, id uuid not null, tokenHash varchar(64) not null, primary key (id));
alter table if exists Answer add constraint FKfiomvt17psxodcis3d8nmopx8 foreign key (question_id) references Question;
alter table if exists ContestantQuizSession add constraint FKnosbcmuxvi9kdi8ca812x61nx foreign key (contestant_id) references Contestant;
alter table if exists ContestantQuizSession add constraint FK486sxboygi5jy9mleibsn6mj8 foreign key (quizSession_id) references QuizSession;
alter table if exists Question add constraint FKcfk2lqxngafrq0vyrjemeiu4r foreign key (category_id) references Category;
alter table if exists QuizSession add constraint FK9ho4wfo31nv1ak5m1k1ccm0cy foreign key (category_id) references Category;
alter table if exists QuizSession_Question add constraint FK2ioqf5c205k1jp9htob5rqbms foreign key (questions_id) references Question;
alter table if exists QuizSession_Question add constraint FKixr6cdltg5x25aktw63uclbke foreign key (QuizSession_id) references QuizSession;
alter table if exists refresh_sessions add constraint FKs5uapftvde1o4wl0jq5ln4d1p foreign key (user_id) references app_users;
